package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The guarded replay start's verdict matrix (design notes, D20; issues #140
 * and #223), pinned at the engine level with a scripted-touch journal —
 * deterministic coroutine sequencing, no timing:
 *
 * - a touch that finds the header ([WorkflowHeaderTouch]) continues and marks
 *   the run's history observed, anchoring the admin fence (issue #223);
 * - a touch finding no header before any observation is the sticky first-run
 *   verdict — one read touch per ordinary first run, fence anchored at 0;
 * - a touch finding no header **after** observation aborts the invocation
 *   with [WorkflowHistoryPrunedException] before the journaled call runs — a
 *   write over the pruned journal is impossible;
 * - a touch whose fence no longer matches the anchor aborts a journaled
 *   **step write** (and the host's finalization) with
 *   [WorkflowFenceChangedException] before the write runs — an [AdminWriteOps]
 *   kill or retry committed under the invocation, and the admin verdict
 *   stands; reads are never fence-checked;
 * - the first successful [Journal.markRunning] ends the guard for reads;
 *   step writes keep re-touching;
 * - the host-side finalization seam ([WorkflowContext.finalizeRun]) goes
 *   through the same rule.
 *
 * The scripted verdicts stand in for a prune or an admin write committing
 * between accesses (the real interleaves are pinned per backend by the
 * run-start-vs-prune and run-fence contracts in suspendo-test).
 */
class GuardedReplayStartSpec : FunSpec() {

    init {
        test("a first run pays exactly one read touch and anchors the fence at 0") {
            val wf = WorkflowId("guard-first-${System.nanoTime()}")
            val journal = InMemoryJournal()
            val counting = TouchCountingJournal(journal)

            val result = Suspendo.workflow(wf, counting) {
                step("a") { """{"a":1}""" }
                step("b") { """{"b":2}""" }
            }

            result shouldBe """{"b":2}"""
            // One read touch (the sticky no-header verdict at step a's lookup);
            // every step write then pays its fence-checked touch (issue #223):
            // markRunning(a), complete(a), markRunning(b), complete(b).
            counting.touches.get() shouldBe 5
            journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
        }

        test("a replay with an alive header touches for its reads until the first markRunning ends the guard") {
            val wf = WorkflowId("guard-replay-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val counting = TouchCountingJournal(journal)

            Suspendo.workflow(wf, counting) {
                step("a") { """{"a":1}""" } // Completed — skipped, guarded read
                step("b") { """{"b":2}""" } // re-executed under the guard
            }

            // lookup(a), lookup(b), then the step-write fence touches:
            // markRunning(b), complete(b) (issue #223 — the fence never ends
            // for writes).
            counting.touches.get() shouldBe 4
            journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
        }

        test("touch null after observation aborts the invocation typed and never writes") {
            val wf = WorkflowId("guard-abort-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch0, null))
            var bodyAfterAbort = false

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" } // touch found — history observed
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

        test("a step write under a moved fence aborts typed before the write") {
            val wf = WorkflowId("guard-fence-markrunning-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf) // header FAILED, fence 0
            // lookup(a) observes the fence; the kill commits; step b's lookup
            // (a read — never fence-checked) sees the moved header; the stale
            // writer dies at its markRunning.
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch0, touch1, touch1))
            var bodyAfterAbort = false

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" }
                    step("b") {
                        bodyAfterAbort = true
                        """{"b":2}"""
                    }
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowFenceChangedException>()
            scripted.consumedVerdicts shouldBe 3
            scripted.stepWrites.get() shouldBe 0
            bodyAfterAbort shouldBe false
            journal.lookup(StepRef(wf, "b")).shouldBeNull()
        }

        test("a fenced complete aborts after the body ran — the write never lands") {
            val wf = WorkflowId("guard-fence-complete-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            // The kill commits between markRunning(b) and complete(b): the
            // body ran (side effects are the author's problem — the engine
            // cannot un-run a step), but its completion is refused.
            val scripted = ScriptedTouchJournal(
                journal,
                verdicts = listOf(touch0, touch0, touch0, touch1),
            )

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" }
                    step("b") { """{"b":2}""" }
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowFenceChangedException>()
            scripted.stepWrites.get() shouldBe 0
            journal.lookup(StepRef(wf, "b")).shouldBeNull()
        }

        test("a fenced fail aborts instead of journaling the failure") {
            val wf = WorkflowId("guard-fence-fail-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(
                journal,
                verdicts = listOf(touch0, touch0, touch0, touch1),
            )

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" }
                    step("b") { error("boom") }
                }
            }

            // The admin verdict stands: the fence abort replaces the step's own
            // failure — a killed run cannot be re-failed by its stale writer.
            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowFenceChangedException>()
            scripted.stepWrites.get() shouldBe 0
            journal.lookup(StepRef(wf, "b")).shouldBeNull()
        }

        test("a fresh invocation anchors at the moved fence and runs") {
            val wf = WorkflowId("guard-fence-fresh-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            // Every touch answers the moved fence — the invocation started
            // after the admin write: a clean anchor, the run executes.
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch1, touch1, touch1, touch1))

            val result = Suspendo.workflow(wf, scripted) {
                step("a") { """{"a":1}""" }
                step("b") { """{"b":2}""" }
            }

            result shouldBe """{"b":2}"""
            journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
        }

        test("a first run under a header that appeared mid-invocation is fenced off the moment it moves") {
            val wf = WorkflowId("guard-fence-first-${System.nanoTime()}")
            val journal = InMemoryJournal()
            // First touch answers null — a first run, fence anchored at 0.
            // The header that appears afterwards (the invocation's own
            // markRunning creates it at fence 0) is fine; a moved fence is a
            // kill that created a bumped header under this invocation.
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(null, touch0, touch1))

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" }
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowFenceChangedException>()
            scripted.stepWrites.get() shouldBe 0
            journal.lookup(StepRef(wf, "a")).shouldBeNull()
        }

        test("reads are never fence-checked — a moved fence cannot abort a read-only replay") {
            val wf = WorkflowId("guard-fence-reads-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.complete(StepRef(wf, "b"), StepOutcome.Completed("""{"b":2}"""))
            journal.markWorkflowFailed(wf)
            // Both lookups see the moved fence; both steps are Completed, so
            // the replay writes nothing and must not abort.
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch1, touch1))

            val result = Suspendo.workflow(wf, scripted) {
                step("a") { """{"a":1}""" }
                step("b") { """{"b":2}""" }
            }

            result shouldBe """{"b":2}"""
            scripted.stepWrites.get() shouldBe 0
        }

        test("finalizeRun after a pruned touch aborts and never writes the verdict") {
            val wf = WorkflowId("guard-finalize-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch0, null))
            val verdictWrite = AtomicBoolean(false)

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" } // Completed — skipped, guarded read (touch found)
                    finalizeRun { journal.markWorkflowCompleted(wf) } // touch null — pruned mid-replay
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowHistoryPrunedException>()
            verdictWrite.get() shouldBe false
            scripted.consumedVerdicts shouldBe 2
            // The verdict never landed: the header is still the seeded FAILED one,
            // so a producer-side signal against the id is still rejected as terminal.
            Suspendo.sendSignal(journal, wf, "probe", null as String?) shouldBe SendSignalResult.WorkflowAlreadyTerminal(wf)
        }

        test("finalizeRun under a moved fence aborts and never writes the verdict") {
            val wf = WorkflowId("guard-finalize-fence-${System.nanoTime()}")
            val journal = InMemoryJournal()
            journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
            journal.markWorkflowFailed(wf)
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf(touch0, touch1))
            val verdictWrite = AtomicBoolean(false)

            val failure = runCatching {
                Suspendo.workflow(wf, scripted) {
                    step("a") { """{"a":1}""" } // Completed — skipped, guarded read (anchor 0)
                    finalizeRun { verdictWrite.set(true); journal.markWorkflowCompleted(wf) } // fence 1 — killed mid-replay
                }
            }

            failure.exceptionOrNull().shouldBeInstanceOf<WorkflowFenceChangedException>()
            verdictWrite.get() shouldBe false
            scripted.consumedVerdicts shouldBe 2
        }

        test("finalizeRun on a first run writes the verdict without a touch") {
            val wf = WorkflowId("guard-finalize-first-${System.nanoTime()}")
            val journal = InMemoryJournal()
            val scripted = ScriptedTouchJournal(journal, verdicts = listOf())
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

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touches.incrementAndGet()
        return delegate.touchWorkflowHeader(workflowId)
    }
}

private val touch0 = WorkflowHeaderTouch(0)
private val touch1 = WorkflowHeaderTouch(1)

/**
 * Feeds [verdicts] to the engine's touch calls in order, then falls back to the
 * delegate; counts how many verdicts were consumed and how many step
 * completions reached the journal — the "never writes" observables. A `null`
 * verdict is the no-header answer (a first run, or a pruned run); a
 * [WorkflowHeaderTouch] verdict answers with that header's admin fence.
 */
private class ScriptedTouchJournal(
    private val delegate: InMemoryJournal,
    private val verdicts: List<WorkflowHeaderTouch?>,
) : Journal by delegate {

    var consumedVerdicts = 0
        private set

    val stepWrites = AtomicInteger(0)

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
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
