package dev.suspendo.test

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.hours

class RunWorkflowSpec : FunSpec({

    test("a workflow body runs and returns its result") {
        val engine = TestWorkflowEngine()
        val result = engine.runWorkflow(WorkflowId("wf-1")) {
            step("fetch") { "A" } + step("charge") { "B" }
        }
        result shouldBe "AB"
    }

    test("delay inside a step is virtual — no real sleep") {
        val engine = TestWorkflowEngine()
        engine.runWorkflow(WorkflowId("wf-1")) {
            delay(100.hours)
            step("woke-up") { "after a 100h virtual delay" }
        } shouldBe "after a 100h virtual delay"
    }

    test("completed steps are skipped on replay after a simulated crash") {
        val engine = TestWorkflowEngine()
        var crashes = 0
        var fetchAttempts = 0
        var chargeAttempts = 0

        val result = engine.runWorkflow(WorkflowId("wf-1")) {
            val first = step("fetch") { fetchAttempts++; "payload-1" }
            // first incarnation crashes after "fetch" completed
            if (crashes == 0) {
                crashes++
                simulateCrash()
            }
            val second = step("charge") { chargeAttempts++; "payload-2" }
            "$first-$second"
        }

        crashes shouldBe 1
        fetchAttempts shouldBe 1 // completed before the crash: restored, never re-ran
        chargeAttempts shouldBe 1 // never reached before the crash: ran once on replay
        result shouldBe "payload-1-payload-2"
    }

    test("a step in flight at crash time re-executes its block on replay") {
        val engine = TestWorkflowEngine()
        var crashes = 0
        var attempts = 0

        engine.runWorkflow(WorkflowId("wf-1")) {
            step("in-flight") {
                attempts++
                if (crashes == 0) {
                    crashes++
                    simulateCrash() // dies mid-step, nothing journaled yet
                }
                "done"
            }
        }

        crashes shouldBe 1
        attempts shouldBe 2 // design notes D2: RUNNING at crash re-runs
        engine.journal.lookup(StepRef(WorkflowId("wf-1"), "in-flight")) shouldBe
            StepOutcome.Completed("done")
    }

    test("a crashing step journals no outcome — the block may re-run idempotently") {
        val engine = TestWorkflowEngine()
        shouldThrow<WorkflowReplayExhaustedException> {
            engine.runWorkflow(WorkflowId("wf-1")) {
                step("dies-every-time") { simulateCrash(); "never recorded" }
            }
        }
        engine.journal.lookup(StepRef(WorkflowId("wf-1"), "dies-every-time")) shouldBe null
    }

    test("a failing step propagates the original exception and journals Failed") {
        val engine = TestWorkflowEngine()
        shouldThrow<IllegalStateException> {
            engine.runWorkflow(WorkflowId("wf-1")) {
                step("charge") { error("gateway down") }
            }
        }
        engine.journal.lookup(StepRef(WorkflowId("wf-1"), "charge")) shouldBe
            StepOutcome.Failed("gateway down", retryable = false)
    }

    test("a recorded failure is not terminal — the block re-executes") {
        val engine = TestWorkflowEngine()
        val ref = StepRef(WorkflowId("wf-1"), "charge")
        engine.journal.fail(ref, StepOutcome.Failed("recorded failure", retryable = true))
        var attempts = 0

        val result = engine.runWorkflow(WorkflowId("wf-1")) {
            step("charge") { attempts++; "recovered" }
        }

        attempts shouldBe 1 // at-least-once: a Failed record re-runs the block
        result shouldBe "recovered"
    }

    test("a cancelled step propagates without journaling a failure") {
        val engine = TestWorkflowEngine()
        shouldThrow<CancellationException> {
            engine.runWorkflow(WorkflowId("wf-1")) {
                step("charge") { throw CancellationException("host shutting down") }
            }
        }
        engine.journal.lookup(StepRef(WorkflowId("wf-1"), "charge")) shouldBe null
    }

    test("simulateCrash between runs keeps the journal and skips completed steps") {
        val engine = TestWorkflowEngine()
        var attempts = 0

        engine.runWorkflow(WorkflowId("wf-1")) {
            step("fetch") { attempts++; "payload" }
            "run-1"
        }
        engine.simulateCrash() // between runs: resets engine state, does not throw

        val result = engine.runWorkflow(WorkflowId("wf-1")) {
            val fetch = step("fetch") { attempts++; "payload" }
            "$fetch!"
        }

        attempts shouldBe 1
        result shouldBe "payload!"
    }

    test("the crash-replay budget is bounded") {
        val engine = TestWorkflowEngine(maxReplays = 3)
        var incarnations = 0

        shouldThrow<WorkflowReplayExhaustedException> {
            engine.runWorkflow(WorkflowId("wf-1")) {
                incarnations++
                simulateCrash()
            }
        }

        // initial run + maxReplays replays, then the crash loop is reported
        incarnations shouldBe 4
    }

    test("the engine clock is injectable and readable inside the workflow") {
        val clock = VirtualClock()
        val engine = TestWorkflowEngine(clock = clock)

        val result = engine.runWorkflow(WorkflowId("wf-1")) {
            clock.advanceBy(Duration.ofHours(2))
            clock.now().toString()
        }

        result shouldBe Instant.parse("1970-01-01T02:00:00Z").toString()
    }
})
