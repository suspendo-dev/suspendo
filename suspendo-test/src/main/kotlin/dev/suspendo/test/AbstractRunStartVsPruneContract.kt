package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowHistoryPrunedException
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.time.Instant
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared Kotest contract pinning the guarded replay start (design notes, D20;
 * issue #140) on every [RetentionOps][dev.suspendo.core.RetentionOps] backend:
 * a run start and a retention prune serialize, so the outcome is always one of
 * the safe orderings —
 *
 * 1. prune committed **before** the replay reads anything → a clean first run
 *    (D20 frees a pruned user-chosen id);
 * 2. the replay parked between its journal reads and its first journal write
 *    while the prune commits → the losing replay aborts typed
 *    ([WorkflowHistoryPrunedException]) and **never writes** — no header is
 *    resurrected over the emptied journal and no third replay re-executes
 *    completed steps;
 * 3. the replay's first write committed **before** the prune starts → the
 *    header is the prune-excluded `RUNNING` and the prune loses.
 *
 * Plus the host-side finalization rule (a verdict write after a pruned touch
 * must not resurrect a header), the retention-clock consequence (every touch
 * resets the cutoff, so a terminal run kept alive by re-invocation stays
 * unprunable while it keeps being re-invoked), and the touch cost (an ordinary
 * first run pays one read touch; a live run pays none for reads after its
 * first [dev.suspendo.core.Journal.markRunning]; every journaled step write
 * pays its admin-fence touch — issue #223).
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is
 * unavailable, e.g. Docker absent) and [ageHeaders] — the backend-specific way
 * to make seeded headers older than a duration as judged by the backend's own
 * clock, exactly like [AbstractRetentionJournalContract].
 */
public abstract class AbstractRunStartVsPruneContract(
    private val newJournal: () -> Journal?,
    private val ageHeaders: suspend (Collection<WorkflowId>, Duration) -> Unit,
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("the parked replay aborts typed and the header stays gone — the #140 window, flipped") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("runstart-window-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedTerminalRun(journal, wf, counts)
                ageHeaders(listOf(wf), RUN_START_RETENTION)

                var abort: Throwable? = null
                coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val replay = async {
                        runCatching {
                            Suspendo.workflow(
                                wf,
                                ParkedBeforeTouch(journal, parked, release, parkOnTouchNumber = 2),
                                block = abBody(counts),
                            )
                        }
                    }
                    // Deterministic park: the replay's first touch observed the
                    // history (a reads Completed — skipped) and the replay is now
                    // suspended BEFORE the touch that would admit its next read,
                    // holding no locks and no transaction. Re-aging returns the
                    // header to the state the prune's decision reads — the real
                    // interleave where the prune's scan and re-check both precede
                    // the invocation's pending touch — and the prune commits fully
                    // after the invocation observed its history.
                    parked.await()
                    ageHeaders(listOf(wf), RUN_START_RETENTION)
                    val prune = Suspendo.prune(journal, RUN_START_RETENTION, batchSize = 10)
                    prune.prunedRuns shouldBe 1 // the prune wins the window — nothing stopped it
                    prune.stepsDeleted shouldBe 2 // a COMPLETED + b FAILED: the history the replay still trusts
                    release.complete(Unit)
                    abort = replay.await().exceptionOrNull()
                }

                // Flipped from the #140 reproduction: the losing replay aborts typed,
                abort.shouldBeInstanceOf<WorkflowHistoryPrunedException>()
                // the header stays gone (no resurrection over the emptied journal),
                journal.touchWorkflowHeader(wf).shouldBeNull()
                // the amputated rows stay gone,
                journal.lookup(StepRef(wf, "a")).shouldBeNull()
                journal.lookup(StepRef(wf, "b")).shouldBeNull()
                // and the third replay of the id is a clean first run — the
                // double-execution the journal exists to prevent cannot happen.
                Suspendo.workflow(wf, journal, block = abBody(counts))
                counts.a.get() shouldBe 2
                counts.b.get() shouldBe 2
            }

            test("prune committed before the replay reads anything: the re-run is a clean first run") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("runstart-prune-first-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedTerminalRun(journal, wf, counts)
                ageHeaders(listOf(wf), RUN_START_RETENTION)

                Suspendo.prune(journal, RUN_START_RETENTION, batchSize = 10).prunedRuns shouldBe 1

                // Started AFTER the prune committed: nothing to replay, the engine
                // runs the body from scratch — a legitimate first run (D20).
                Suspendo.workflow(wf, journal, block = abBody(counts))

                counts.a.get() shouldBe 2
                counts.b.get() shouldBe 2
                journal.lookup(StepRef(wf, "a")).shouldBeInstanceOf<StepOutcome.Completed>()
                journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
                // The recreated history lives under a live (RUNNING) header.
                journal.touchWorkflowHeader(wf).shouldNotBeNull()
            }

            test("the replay's first write committed before the prune starts: the prune loses") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("runstart-write-first-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedTerminalRun(journal, wf, counts)
                ageHeaders(listOf(wf), RUN_START_RETENTION)

                coroutineScope {
                    val firstWriteCommitted = CompletableDeferred<Unit>()
                    val replay = async {
                        Suspendo.workflow(wf, SignalAfterFirstWrite(journal, firstWriteCommitted), block = abBody(counts))
                    }
                    // The header is RUNNING again — the run is live (prune-excluded)
                    // before the prune even looks at the candidates.
                    firstWriteCommitted.await()
                    val prune = Suspendo.prune(journal, RUN_START_RETENTION, batchSize = 10)
                    prune.prunedRuns shouldBe 0
                    prune.stepsDeleted shouldBe 0
                    replay.await()
                }

                // The safe outcome: the committed history survives untouched, and the
                // same id replayed again skips a — exactly once across invocations.
                journal.lookup(StepRef(wf, "a")).shouldBeInstanceOf<StepOutcome.Completed>()
                Suspendo.workflow(wf, journal, block = abBody(counts))
                counts.a.get() shouldBe 1
                counts.b.get() shouldBe 2
            }

            test("a finalization after a pruned touch does not resurrect a header — the abort surfaces") {
                val journal = checkNotNull(newJournal())
                val j = journal
                val wf = WorkflowId("runstart-finalize-${UUID.randomUUID()}")
                // Seed a fully-completed terminal run: both steps Completed, header
                // FAILED. A replay of it performs zero writes — the guard stays
                // active all the way to the host's terminal verdict.
                j.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
                j.complete(StepRef(wf, "b"), StepOutcome.Completed("""{"b":2}"""))
                (j as ScheduleJournal).finishScheduledRun(wf, completed = false)
                ageHeaders(listOf(wf), RUN_START_RETENTION)

                var abort: Throwable? = null
                coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val replay = async {
                        runCatching {
                            Suspendo.workflow(wf, ParkedBeforeTouch(j, parked, release, parkOnTouchNumber = 3)) {
                                step("a") { """{"a":1}""" } // Completed — skipped, guarded read
                                step("b") { """{"b":2}""" } // Completed — skipped, guarded read
                                // The host's terminal verdict, a journaled-context
                                // call (D20): admitted only while the header lives.
                                finalizeRun { (j as ScheduleJournal).finishScheduledRun(wf, completed = true) }
                            }
                        }
                    }
                    // Parked before the finalization's own touch; re-aging and the
                    // prune place the same commit-after-observation interleave as
                    // in the window case — the verdict must not resurrect.
                    parked.await()
                    ageHeaders(listOf(wf), RUN_START_RETENTION)
                    Suspendo.prune(journal, RUN_START_RETENTION, batchSize = 10).prunedRuns shouldBe 1
                    release.complete(Unit)
                    abort = replay.await().exceptionOrNull()
                }

                // The finalization write never ran: the abort surfaced from the
                // invocation and the verdict could not resurrect the header.
                abort.shouldBeInstanceOf<WorkflowHistoryPrunedException>()
                j.touchWorkflowHeader(wf).shouldBeNull()
                j.lookup(StepRef(wf, "a")).shouldBeNull()
                j.lookup(StepRef(wf, "b")).shouldBeNull()
            }

            test("a terminal-header run kept alive by re-invocation stays unprunable (the touch resets the clock)") {
                val journal = checkNotNull(newJournal())
                val j = journal
                val wf = WorkflowId("runstart-clock-${UUID.randomUUID()}")
                // A terminal run with one already-FIRED timer — the timer-only
                // wake-up shape: the re-invocation consumes nothing and writes
                // nothing, it only reads (and touches).
                j.scheduleTimer(TimerRecord(TimerRef(wf, "remind"), SEED_NOW, TimerStatus.FIRED))
                (j as ScheduleJournal).finishScheduledRun(wf, completed = false)

                ageHeaders(listOf(wf), RUN_START_RETENTION)
                Suspendo.countPrunable(journal, RUN_START_RETENTION) shouldBe 1

                // The wake-up re-invocation touches the header before its read —
                // the retention clock resets and the run is unprunable again.
                Suspendo.workflow(wf, j) {
                    delayUntil("remind", Duration.ofHours(1)) // FIRED — continues past the sleep
                }
                Suspendo.countPrunable(journal, RUN_START_RETENTION) shouldBe 0

                // Once the re-invocations stop and the header ages out again, the
                // prune removes run and timer honestly.
                ageHeaders(listOf(wf), RUN_START_RETENTION)
                val result = Suspendo.prune(journal, RUN_START_RETENTION, batchSize = 10)
                result.prunedRuns shouldBe 1
                result.timersDeleted shouldBe 1
            }

            test("an ordinary first run pays one read touch plus one fence touch per step write") {
                val journal = checkNotNull(newJournal())
                val counting = CountingTouchJournal(journal)
                val wf = WorkflowId("runstart-first-cost-${UUID.randomUUID()}")

                Suspendo.workflow(wf, counting) {
                    step("a") { """{"a":1}""" }
                    step("b") { """{"b":2}""" }
                }

                // One read touch (the sticky no-header verdict at step a's
                // lookup); step b is post-markRunning (header RUNNING,
                // prune-excluded) and its read pays none. Then the #223 fence
                // touches — every journaled step write re-touches and compares:
                // markRunning(a), complete(a), markRunning(b), complete(b).
                counting.touches.get() shouldBe 5
            }

            test("the guard ends for reads at the first markRunning; step writes keep their fence touches") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("runstart-guard-end-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedTerminalRun(journal, wf, counts)
                val counting = CountingTouchJournal(journal)

                Suspendo.workflow(wf, counting, block = abBody(counts))

                // Reads: lookup(a), lookup(b), and the markRunning(b) guard
                // write. complete(b) runs after the guard ended for reads and
                // pays only its #223 fence touch. Step b's seeded Failed record
                // is not terminal, so the replay re-executes it.
                counting.touches.get() shouldBe 4
                counts.a.get() shouldBe 1
                counts.b.get() shouldBe 2
            }
        }
    }

    /**
     * Seeds one terminal run under [wf] the way the #140 reproduction did: step
     * a completes, step b fails (single attempt, so the invocation rethrows the
     * original error), and the host finalizes the header FAILED — ordinary
     * replay failures never reach the header, [ScheduleJournal]
     * .finishScheduledRun(completed = false) is the explicit terminal lever.
     */
    private suspend fun seedTerminalRun(journal: Journal, wf: WorkflowId, counts: InvocationCounts) {
        val failure = runCatching {
            Suspendo.workflow(wf, journal) {
                step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                step("b") { counts.b.incrementAndGet(); error("boom") }
            }
        }
        failure.exceptionOrNull().shouldBeInstanceOf<IllegalStateException>()
        (journal as ScheduleJournal).finishScheduledRun(wf, completed = false)
    }

    /** The deterministic A→B body every replay after run 1 executes (same step sequence — the D2 replay contract). */
    private fun abBody(counts: InvocationCounts): suspend WorkflowContext.() -> String? = {
        step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
        step("b") { counts.b.incrementAndGet(); """{"b":2}""" }
    }

    /** Per-body invocation counters — the double-execution observables of this contract. */
    private class InvocationCounts {
        val a = AtomicInteger(0)
        val b = AtomicInteger(0)
    }

    public companion object {
        /** The retention window every contract test ages its runs past. */
        public val RUN_START_RETENTION: Duration = Duration.ofHours(1)

        /** The seeded timer's due instant — already FIRED, the due time is only a label. */
        public val SEED_NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
}

/**
 * The contract's window seam: parks the replayed invocation **before** the
 * [parkOnTouchNumber]-th guarded touch delegates — a pure coroutine handshake,
 * no sleep and no timing race. While parked, the replay holds no locks and no
 * transaction, and the caller reconstructs the commit-after-observation
 * interleave the guard exists for (re-age the header, run the prune to
 * completion); on release, the touch delegates into the pruned aftermath and
 * answers `null` against the already-observed history — the engine's typed
 * abort. Parking on the first touch instead (no observation yet) is the other
 * safe ordering: the prune committed before the replay read anything, so the
 * resumed invocation is a clean first run.
 */
private class ParkedBeforeTouch(
    private val delegate: Journal,
    private val parked: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
    private val parkOnTouchNumber: Int,
) : Journal by delegate {

    private var touchCount = 0

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touchCount++
        if (touchCount == parkOnTouchNumber) {
            parked.complete(Unit)
            release.await()
        }
        return delegate.touchWorkflowHeader(workflowId)
    }
}

/**
 * The safe-side seam: signals [firstWriteCommitted] only AFTER the replay's
 * first write has committed — the ordering in which the prune must lose.
 */
private class SignalAfterFirstWrite(
    private val delegate: Journal,
    private val firstWriteCommitted: CompletableDeferred<Unit>,
) : Journal by delegate {

    private var signaled = false

    override suspend fun markRunning(ref: StepRef) {
        delegate.markRunning(ref)
        if (!signaled) {
            signaled = true
            firstWriteCommitted.complete(Unit)
        }
    }
}

/** Counts [Journal.touchWorkflowHeader] calls around a delegating journal — the first-run cost observables. */
private class CountingTouchJournal(
    private val delegate: Journal,
) : Journal by delegate {

    val touches = AtomicInteger(0)

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touches.incrementAndGet()
        return delegate.touchWorkflowHeader(workflowId)
    }
}
