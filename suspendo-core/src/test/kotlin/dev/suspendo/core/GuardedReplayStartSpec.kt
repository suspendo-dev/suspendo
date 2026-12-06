package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The guarded replay start's verdict matrix (design notes, D20; issue #140),
 * pinned at the engine level with a scripted-touch journal — deterministic
 * coroutine sequencing, no timing: a touch that finds the header continues and
 * marks the run's history observed; a touch finding no header before any
 * observation is the sticky first-run verdict (one touch per ordinary first
 * run); a touch finding no header **after** observation aborts the invocation
 * with [WorkflowHistoryPrunedException] before the journaled call runs — a
 * write over the pruned journal is impossible; the first successful
 * [Journal.markRunning] ends the guard; and the host-side finalization seam
 * ([WorkflowContext.finalizeRun]) goes through the same rule.
 *
 * The scripted verdicts stand in for a prune committing between accesses (the
 * real prune interleave is pinned per backend by the run-start-vs-prune
 * contract in suspendo-test).
 */
class GuardedReplayStartSpec : FunSpec() {

    init {
        test("a first run pays exactly one touch — the sticky no-header verdict") {
            val wf = WorkflowId("guard-first-${System.nanoTime()}")
            val journal = InMemoryJournal()
            val counting = TouchCountingJournal(journal)

            val result = Suspendo.workflow(wf, counting) {
                step("a") { """{"a":1}""" }
                step("b") { """{"b":2}""" }
            }

            result shouldBe """{"b":2}"""
            counting.touches.get() shouldBe 1
            journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
        }

        test("a replay with an alive header touches until its first markRunning ends the guard") {
            val wf = WorkflowId("guard-replay-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val counting = TouchCountingJournal(journal)

            Suspendo.workflow(wf, counting) {
                step("a") { """{"a":1}""" } // Completed — skipped, guarded read
                step("b") { """{"b":2}""" } // re-executed under the guard
            }

            // lookup(a), lookup(b), the guarded markRunning(b) — complete(b) runs
            // after the guard ended and pays no touch.
            counting.touches.get() shouldBe 3
            journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
        }

        test("touch false after observation aborts the invocation typed and never writes") {
            val wf = WorkflowId("guard-abort-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(journal, verdicts = booleanArrayOf(true, false))
            var bodyAfterAbort = false

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" } // touch true — history observed
                    step("b") {
                        bodyAfterAbort = true
                        """{"b":2}"""
                    }
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowHistoryPrunedException>()
            // The abort happened at the second touch, before step b's lookup ran —
            // and the invocation never wrote.
            scripted.consumedVerdicts shouldBe 2
            scripted.stepWrites.get() shouldBe 0
            bodyAfterAbort shouldBe false
            journal.lookup(StepRef(wf, "b")).shouldBeNull()
        }

        test("finalizeRun after a pruned touch aborts and never writes the verdict") {
            val wf = WorkflowId("guard-finalize-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(journal, verdicts = booleanArrayOf(true, false))
            val verdictWrite = AtomicBoolean(false)

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" } // Completed — skipped, guarded read (touch true)
                    finalizeRun { journal.markWorkflowCompleted(wf) } // touch false — pruned mid-replay
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowHistoryPrunedException>()
            verdictWrite.get() shouldBe false
            scripted.consumedVerdicts shouldBe 2
            // The verdict never landed: the header is still the seeded FAILED one,
            // so a producer-side signal against the id is still rejected as terminal.
            Suspendo.sendSignal(journal, wf, "probe", null as String?) shouldBe SendSignalResult.WorkflowAlreadyTerminal(wf)
        }

        test("finalizeRun on a first run writes the verdict without a touch") {
            val wf = WorkflowId("guard-finalize-first-${System.nanoTime()}")
            val journal = InMemoryJournal()
            val scripted = ScriptedTouchJournal(journal, verdicts = booleanArrayOf())
            val verdictWrite = AtomicBoolean(false)

            Suspendo.workflow(wf, scripted) {
                finalizeRun {
                    verdictWrite.set(true)
                    journal.markWorkflowCompleted(wf)
                }
            }

            verdictWrite.get() shouldBe true
            scripted.consumedVerdicts shouldBe 0 // no history observed — the verdict needs no touch
        }
    }
}

/** Counts [Journal.touchWorkflowHeader] calls around a delegating journal. */
private class TouchCountingJournal(
    private val delegate: InMemoryJournal,
) : Journal by delegate {

    val touches = AtomicInteger(0)

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): Boolean {
        touches.incrementAndGet()
        return delegate.touchWorkflowHeader(workflowId)
    }
}

/**
 * Feeds [verdicts] to the engine's touch calls in order, then falls back to the
 * delegate; counts how many verdicts were consumed and how many step
 * completions reached the journal — the "never writes" observables.
 */
private class ScriptedTouchJournal(
    private val delegate: InMemoryJournal,
    private val verdicts: BooleanArray,
) : Journal by delegate {

    var consumedVerdicts = 0
        private set

    val stepWrites = AtomicInteger(0)

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): Boolean {
        if (consumedVerdicts < verdicts.size) {
            return verdicts[consumedVerdicts++]
        }
        return delegate.touchWorkflowHeader(workflowId)
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        stepWrites.incrementAndGet()
        delegate.complete(ref, outcome)
    }
}
