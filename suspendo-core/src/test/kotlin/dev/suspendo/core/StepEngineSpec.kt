package dev.suspendo.core

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CancellationException

/**
 * Journal decorator simulating a process death inside [Journal.complete]:
 * the block's effects happened, but the Completed record never landed —
 * exactly the crash window that makes replay re-execute a step.
 */
private class CrashingOnCompleteJournal(private val delegate: Journal) : Journal by delegate {
    var crashOnComplete = false

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        check(!crashOnComplete) { "simulated process death before the Completed record landed" }
        delegate.complete(ref, outcome)
    }
}

class StepEngineSpec : FunSpec({

    test("a completed step is skipped: the recorded payload is returned without running the block") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        journal.complete(StepRef(workflowId, "charge"), StepOutcome.Completed("recorded-42"))
        var blockRuns = 0

        val result = Suspendo.workflow(workflowId, journal) {
            step("charge") {
                blockRuns += 1
                "fresh-compute"
            }
        }

        result shouldBe "recorded-42"
        blockRuns shouldBe 0
    }

    test("a fresh step runs its block and journals the Completed payload") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")

        val result = Suspendo.workflow(workflowId, journal) {
            step("charge") { "42" }
        }

        result shouldBe "42"
        journal.lookup(StepRef(workflowId, "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
    }

    test("a step that was running at crash time re-executes its block on replay") {
        val crashing = CrashingOnCompleteJournal(InMemoryJournal()).apply { crashOnComplete = true }
        val workflowId = WorkflowId("wf-1")
        var blockRuns = 0

        // attempt 1: the block ran, then the process died before the record landed
        val crashed = shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, crashing) {
                step("charge") {
                    blockRuns += 1
                    "42"
                }
            }
        }
        crashed.message shouldBe "simulated process death before the Completed record landed"
        blockRuns shouldBe 1
        crashing.lookup(StepRef(workflowId, "charge")) shouldBe null

        // attempt 2 (replay): the block re-runs — the interrupted attempt left no record
        crashing.crashOnComplete = false
        val replayed = Suspendo.workflow(workflowId, crashing) {
            step("charge") {
                blockRuns += 1
                "42"
            }
        }

        replayed shouldBe "42"
        blockRuns shouldBe 2
        crashing.lookup(StepRef(workflowId, "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
    }

    test("a failed step re-executes its block on replay and the new attempt supersedes the failed record") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        val ref = StepRef(workflowId, "charge")
        journal.fail(ref, StepOutcome.Failed("gateway down", retryable = false))
        var blockRuns = 0

        val result = Suspendo.workflow(workflowId, journal) {
            step("charge") {
                blockRuns += 1
                "42"
            }
        }

        result shouldBe "42"
        blockRuns shouldBe 1
        journal.lookup(ref).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
    }

    test("a duplicate step name in one invocation fails fast") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        var secondBlockRan = false

        val thrown = shouldThrowExactly<DuplicateStepException> {
            Suspendo.workflow(workflowId, journal) {
                step("charge") { "42" }
                step("charge") {
                    secondBlockRan = true
                    "43"
                }
            }
        }

        thrown.workflowId shouldBe workflowId
        thrown.stepName shouldBe "charge"
        thrown.message shouldBe
            "Duplicate step name 'charge' in workflow 'wf-1' — step names must be unique per workflow run"
        secondBlockRan shouldBe false
        // the first attempt landed before the duplicate failed fast
        journal.lookup(StepRef(workflowId, "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
    }

    test("re-registering the same step name on a replay is not a duplicate") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        Suspendo.workflow(workflowId, journal) {
            step("charge") { "42" }
        }
        var blockRuns = 0

        val result = Suspendo.workflow(workflowId, journal) {
            step("charge") {
                blockRuns += 1
                "42"
            }
        }

        result shouldBe "42"
        blockRuns shouldBe 0
    }

    test("a throwing block journals Failed and propagates the original exception") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        val boom = IllegalStateException("boom")

        val thrown = shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, journal) {
                step("charge") { throw boom }
            }
        }

        thrown.shouldBeSameInstanceAs(boom)
        journal.lookup(StepRef(workflowId, "charge")) shouldBe StepOutcome.Failed("boom", retryable = false)
    }

    test("cancellation propagates without journaling a failure") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        val cancelled = CancellationException("workflow cancelled")

        val thrown = shouldThrowExactly<CancellationException> {
            Suspendo.workflow(workflowId, journal) {
                step("charge") { throw cancelled }
            }
        }

        thrown.shouldBeSameInstanceAs(cancelled)
        journal.lookup(StepRef(workflowId, "charge")) shouldBe null
    }

    test("a null payload is journaled and replayed as Completed(null), not as an absent record") {
        val journal = InMemoryJournal()
        val workflowId = WorkflowId("wf-1")
        val ref = StepRef(workflowId, "notify")
        var blockRuns = 0

        val first = Suspendo.workflow(workflowId, journal) {
            step("notify") {
                blockRuns += 1
                null
            }
        }
        first shouldBe null
        journal.lookup(ref).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe null

        val replayed = Suspendo.workflow(workflowId, journal) {
            step("notify") {
                blockRuns += 1
                null
            }
        }

        replayed shouldBe null
        blockRuns shouldBe 1
    }

    test("steps with the same name in different workflow runs are journaled independently") {
        val journal = InMemoryJournal()
        Suspendo.workflow(WorkflowId("wf-1"), journal) {
            step("charge") { "42" }
        }
        var blockRuns = 0

        val result = Suspendo.workflow(WorkflowId("wf-2"), journal) {
            step("charge") {
                blockRuns += 1
                "43"
            }
        }

        result shouldBe "43"
        blockRuns shouldBe 1
        journal.lookup(StepRef(WorkflowId("wf-1"), "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
        journal.lookup(StepRef(WorkflowId("wf-2"), "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "43"
    }
})
