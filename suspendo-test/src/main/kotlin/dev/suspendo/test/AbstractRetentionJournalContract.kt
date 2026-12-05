package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.EventJournal
import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Shared Kotest contract every [RetentionOps] backend must satisfy (design
 * notes, D20; issue #119): the prunable/never-pruned sets, the bounded batch
 * with honest counts, the never-a-non-terminal and never-prune-unknown-intent
 * invariants, bounded convergence (nothing a prune leaves behind can outclean
 * the next call), and user-chosen `WorkflowId` reuse after a prune.
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is
 * unavailable, e.g. Docker absent) and [ageHeaders] — the backend-specific way
 * to make seeded headers older than a duration as judged by the backend's own
 * clock (Postgres ages `updated_at` in SQL against `now()`; the testkit journal
 * ages against its injected `Clock`). The backend clock is what judges the
 * cutoff on every backend — the contract never passes an application instant.
 */
public abstract class AbstractRetentionJournalContract(
    private val newJournal: () -> RetentionOps?,
    private val ageHeaders: suspend (Collection<WorkflowId>, Duration) -> Unit,
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("prune deletes terminal-run history and reports honest per-table counts") {
                val journal = checkNotNull(newJournal()) as Journal
                val j = journal
                val wf = WorkflowId("retention-full-${UUID.randomUUID()}")
                val eventJournal = journal as? EventJournal
                seedRun(journal, wf, intents = false)
                val queueRun = seedTerminalQueueRun(journal)
                ageHeaders(listOf(wf, queueRun), PRUNE_RETENTION)

                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 2

                val result = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10)

                result shouldBe PruneResult(
                    prunedRuns = 2,
                    stepsDeleted = 2,
                    timersDeleted = 1,
                    signalsDeleted = 1,
                    signalWaitsDeleted = 1,
                    sideEffectsDeleted = 1,
                    queueItemsDeleted = 1,
                    eventsDeleted = if (eventJournal != null) 1 else 0,
                )
                j.lookup(StepRef(wf, "charge")).shouldBeNull()
                j.lookupTimer(TimerRef(wf, "remind")).shouldBeNull()
                (journal as SignalJournal).lookupSignalWait(SignalWaitRef(wf, "approval")).shouldBeNull()
                (journal as SignalJournal).listSignals(wf, null).shouldBeEmpty()
                // vanished after seen (D20): the pruned reply row answers Missing —
                // the polled update provably existed, so this is a typed prune for callers
                (journal as UpdateJournal).lookupUpdateReply(seedUpdateId) shouldBe UpdateReplyLookup.Missing
                (journal as QueueJournal).getQueueItem(checkNotNull(seedQueueItemId)).shouldBeNull()
                // events are run history too (D21): pruned with the run, no status filter —
                // and a backend without the EventJournal capability has no event rows to prune
                eventJournal?.pollLatestEvent(wf, "progress", null).shouldBeNull()
            }

            test("never a non-terminal run: a run whose header is not terminal is never pruned regardless of age") {
                val journal = checkNotNull(newJournal()) as Journal
                val wf = WorkflowId("retention-running-${UUID.randomUUID()}")
                // markRunning is the shared protocol for a run in flight: on SQL
                // backends it upserts a RUNNING header, on the testkit the run stays
                // headerless (no verdict recorded) — either way it is not terminal
                // and must be invisible to the prune at any age.
                (journal as Journal).markRunning(StepRef(wf, "work"))
                (journal as Journal).complete(StepRef(wf, "work"), StepOutcome.Completed("""{"w":1}"""))
                ageHeaders(listOf(wf), PRUNE_RETENTION)

                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 0
                val result = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10)

                result.prunedRuns shouldBe 0
                (journal as Journal).lookup(StepRef(wf, "work")).shouldBeInstanceOf<StepOutcome.Completed>()
            }

            test("unknown-outcome side-effect intents are never pruned even when their run is terminal and ancient") {
                val journal = checkNotNull(newJournal()) as Journal
                val wf = WorkflowId("retention-intent-${UUID.randomUUID()}")
                seedRun(journal, wf, intents = true)
                ageHeaders(listOf(wf), PRUNE_RETENTION)

                val result = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10)

                result.prunedRuns shouldBe 1
                result.sideEffectsDeleted shouldBe 1 // the COMPLETED row goes with its run
                val unresolved = StepRef(wf, "mail-unknown")
                val record = (journal as SideEffectJournal).lookupSideEffect(unresolved)
                record.shouldNotBeNull()
                record.status shouldBe SideEffectStatus.INTENT_RECORDED
                // D20: the resolution guard reads the row, not the header — the
                // evidence stays resolvable after the run's history is gone.
                (journal as SideEffectResolutionOps)
                    .resolveCompleted(unresolved, """{"resolved":true}""") shouldBe SideEffectResolutionResult.RESOLVED
            }

            test("a pruned run releases its user-chosen WorkflowId: starting it again is a first run") {
                val journal = checkNotNull(newJournal()) as Journal
                val wf = WorkflowId("retention-reuse-${UUID.randomUUID()}")
                seedRun(journal, wf, intents = false)
                ageHeaders(listOf(wf), PRUNE_RETENTION)
                Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10)

                // Nothing replayed: a second history for the same id executes the
                // body from scratch (a surviving journal row would skip the step).
                val executed = mutableListOf<String>()
                Suspendo.workflow(wf, journal as Journal) {
                    step("charge") {
                        executed += "charge"
                        """{"again":true}"""
                    }
                }

                executed shouldBe listOf("charge")
                // D13 semantic equality: normalizing backends (Postgres jsonb) rewrite the formatting.
                (journal as Journal).lookup(StepRef(wf, "charge")).shouldBeCompletedWithJson("""{"again":true}""")
            }

            test("bounded batches converge to zero with honest counts — nothing the next prune cannot clean") {
                val journal = checkNotNull(newJournal()) as Journal
                val j = journal
                val runs = (1..3).map { n ->
                    WorkflowId("retention-batch-$n-${UUID.randomUUID()}").also { seedRun(journal, it, intents = false) }
                }
                ageHeaders(runs, PRUNE_RETENTION)

                val first = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 2)
                first.prunedRuns shouldBe 2
                first.stepsDeleted shouldBe 4 // two completed steps per seeded run
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 1

                val second = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 2)
                second.prunedRuns shouldBe 1
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 0

                val third = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 2)
                third.prunedRuns shouldBe 0
                third.stepsDeleted shouldBe 0
                for (wf in runs) {
                    j.lookup(StepRef(wf, "charge")).shouldBeNull()
                }
            }
        }
    }

    /**
     * Seeds one terminal run with the full child set: two completed steps, one
     * FIRED timer, one consumed signal with a resolved, replied wait, one
     * COMPLETED side effect, and one outbound event row (D21 — only when the
     * journal implements [EventJournal]; a backend without the capability has
     * no event rows, and its prune reports `eventsDeleted = 0`) — plus, for
     * [intents], one `INTENT_RECORDED` side-effect row that D20 forbids pruning.
     * The header is finalized last.
     */
    private suspend fun seedRun(journal: Journal, wf: WorkflowId, intents: Boolean) {
        val j = journal
        val signalJournal = journal as SignalJournal
        val sideEffectJournal = journal as SideEffectJournal
        // Signals are sent while the header is absent — sends against a terminal
        // header are rejected (the D17 check), so this ordering matters.
        val sent = signalJournal.sendSignal(wf, "approve", """{"n":1}""")
        sent.shouldBeInstanceOf<SendSignalResult.Accepted>()
        seedUpdateId = sent.signalId
        val wait = signalJournal.resolveOrRegisterWait(SignalWaitRef(wf, "approval"), "approve", null, SEED_NOW)
        wait.status shouldBe SignalWaitStatus.RESOLVED
        (journal as UpdateJournal).recordUpdateReply(wf, "approval", """{"ok":true}""")

        j.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
        j.complete(StepRef(wf, "notify"), StepOutcome.Completed(null))
        j.scheduleTimer(TimerRecord(TimerRef(wf, "remind"), SEED_NOW.plusSeconds(3600), TimerStatus.FIRED))
        sideEffectJournal.recordIntent(StepRef(wf, "mail"), "idem-${wf.value}")
        sideEffectJournal.completeSideEffect(StepRef(wf, "mail"), """{"sent":true}""")
        if (intents) sideEffectJournal.recordIntent(StepRef(wf, "mail-unknown"), "idem-unknown-${wf.value}")
        (journal as? EventJournal)?.publishEventRecord(wf, "progress", """{"done":1}""")

        (journal as ScheduleJournal).finishScheduledRun(wf, completed = true)
    }

    /**
     * Seeds one terminal queue consumer run: a `PENDING` item whose deterministic
     * `queue:<queueName>:<itemId>` workflow header is finalized — the item row
     * goes when its run is pruned (D20 deletes queue items by the run's id).
     */
    private suspend fun seedTerminalQueueRun(journal: Journal): WorkflowId {
        val queueName = "retention-queue-${UUID.randomUUID()}"
        val enqueued = (journal as QueueJournal).enqueue(queueName, """{"job":1}""")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        seedQueueItemId = enqueued.itemId
        (journal as ScheduleJournal).finishScheduledRun(enqueued.workflowId, completed = true)
        return enqueued.workflowId
    }

    /** The last seed's update id — the contract asserts its reply row goes with the run. */
    private var seedUpdateId: Long = 0L

    /** The last seed's queue item id — the contract asserts the item row goes with its run. */
    private var seedQueueItemId: QueueItemId? = null

    public companion object {
        /** The retention window every contract test ages its runs past. */
        public val PRUNE_RETENTION: Duration = Duration.ofHours(1)

        /** The seeded wait-resolution instant — the waits carry no deadline, this only labels the call. */
        public val SEED_NOW: Instant = Instant.parse("2026-01-01T00:00:00Z")
    }
}
