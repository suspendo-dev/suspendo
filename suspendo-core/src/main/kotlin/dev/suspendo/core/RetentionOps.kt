package dev.suspendo.core

import java.time.Duration
import kotlin.time.Duration as KotlinDuration

/**
 * Default upper bound on how many workflow runs one [RetentionOps.prune] call
 * deletes (design notes, D20). The caller (or the host scheduler, issue #120)
 * repeats calls until [PruneResult.prunedRuns] comes back below the batch size.
 */
public const val DEFAULT_PRUNE_BATCH_SIZE: Int = 100

/**
 * Honest per-table outcome of one bounded [RetentionOps.prune] call (design
 * notes, D20): every count is the number of rows the call **actually
 * deleted** (`executeUpdate` counts, not candidates selected), so two
 * concurrent prunes converge without double-counting — a pruner that loses a
 * run to a concurrent operation touches zero rows on it and reports it
 * nowhere.
 *
 * The run's own header is the unit of counting: [prunedRuns] is the number of
 * run-transaction commits, and the child counts sum over exactly those runs.
 */
// LongParameterList: the D20 result shape carries one count per journal table
// so operators can see what a prune touched — splitting or grouping them would
// hide the per-table honesty the decision fixes.
@Suppress("LongParameterList")
public data class PruneResult(
    /** Number of terminal workflow runs fully deleted (children first, header last). */
    public val prunedRuns: Int,
    /** Step-journal rows deleted (`suspendo_step_journal`). */
    public val stepsDeleted: Int,
    /** Timer-journal rows deleted (`suspendo_timer_journal`). */
    public val timersDeleted: Int,
    /** Signal rows deleted in both statuses (`suspendo_signals`). */
    public val signalsDeleted: Int,
    /** Signal-wait rows deleted in every status, replies included (`suspendo_signal_waits`). */
    public val signalWaitsDeleted: Int,
    /**
     * Side-effect rows deleted (`suspendo_side_effect_journal`) — never counting
     * `INTENT_RECORDED` rows, which are evidence awaiting resolution (D12) and
     * survive their run's prune.
     */
    public val sideEffectsDeleted: Int,
    /** Queue-item rows deleted by the run's workflow id (`suspendo_queue_items`). */
    public val queueItemsDeleted: Int,
    /**
     * Outbound event rows deleted by the run's workflow id (`suspendo_workflow_events`,
     * D21) — events are run history with no lifecycle of their own, so the delete
     * carries no status filter, unlike side effects.
     */
    public val eventsDeleted: Int,
)

/**
 * Optional backend capability for journal retention: bounded deletion of
 * **terminal-run** history (design notes, D20) — the cleanup the journal
 * otherwise never performs, since replay (D2) is read-the-journal and the
 * library keeps every closed run's rows forever unless the operator asks.
 *
 * Deliberately separate from [Journal] — the same optional-capability pattern
 * as [AdminWriteOps], [SideEffectResolutionOps], [QueueJournal], and
 * [UpdateJournal]: calling [Suspendo.prune] or [Suspendo.countPrunable] on a
 * backend without this interface fails fast with
 * [UnsupportedOperationException].
 *
 * # What is prunable
 *
 * A run is prunable only when its run-header is terminal (`COMPLETED` or
 * `FAILED`) **and** has been so for longer than [retention] — the header's
 * last verdict write is the age. Never pruned, at any age:
 *
 * - `RUNNING` headers — an abandoned run is recovered by [AdminWriteOps.kill]
 *   (terminal from that instant) and becomes prunable by the *next* prune.
 * - `INTENT_RECORDED` side-effect rows without an outcome (D12), even when
 *   their run is terminal and ancient — they are evidence awaiting manual
 *   resolution, and [SideEffectResolutionOps] keeps resolving them after the
 *   header is gone (its guard reads the row, not the header).
 * - `suspendo_schedules` — schedules are configuration, not run history; the
 *   D16 overlap check treats a missing tick header as not-running.
 *
 * Children deleted for a prunable run, children first and header last, each
 * run in its own transaction: steps, timers, signals (both statuses), signal
 * waits (replies included), side effects **except** `INTENT_RECORDED` rows
 * (per-row status filter), queue items (by the run's workflow id), and outbound
 * workflow events (D21 — no status filter, an event has no lifecycle). The
 * header is the only row whose existence defines a run, so it is never
 * outlived by its children and a crash mid-prune rolls the whole run's
 * transaction back — no orphans by construction, and the next prune simply
 * re-selects the still-terminal run.
 *
 * # Who judges time
 *
 * The backend clock only. Postgres computes the cutoff as
 * `now() - retention` inside the prune/count SQL (the D4/D5 database-clock
 * posture — the application never passes timestamps for clock-owned
 * columns); the embedded SQLite backend judges with its journal's injected
 * `Clock`. [retention] is a [Duration], never an application-computed
 * `Instant`, so no call site can smuggle the application clock into the
 * cutoff.
 *
 * # Retry vs prune
 *
 * The delete re-checks terminal status inside the same transaction that
 * deletes, taking child row locks before the header lock — `AdminWriteOps`'s
 * own lock order. A concurrent [AdminWriteOps.retry] that wins flips the
 * header to `RUNNING` and the prune rolls that run's transaction back
 * (children restored); a prune that wins empties the run's step rows, so the
 * retry answers `AdminWriteResult.NOT_FOUND` and its header write (gated
 * behind that row count) never resurrects a pruned run. Exactly one wins.
 *
 * # Migration (Postgres)
 *
 * The prune path needs two indexes the V1–V7 DDL does not carry: apply
 * `db/V8__retention_indexes.sql` (shipped as a classpath resource, the
 * `RETENTION_DDL_RESOURCE` constant of the Postgres module) after V1 and V4 — a partial
 * prunable-candidates index on `suspendo_workflows (updated_at) WHERE status
 * IN ('COMPLETED', 'FAILED')` and an index on `suspendo_signals (workflow_id)`.
 * Postgres is **never** auto-migrated by this module; SQLite has no migration
 * files and provisions its equivalent indexes in place at construction.
 */
public interface RetentionOps {

    /**
     * Returns the number of prunable runs right now — the cheap dry run
     * (design notes, D20): how many [prune] calls of work remain, judged by
     * the backend clock against [retention], without deleting anything.
     *
     * Fails with [IllegalArgumentException] on a negative [retention].
     */
    public suspend fun countPrunable(retention: Duration): Int

    /**
     * [countPrunable] with [retention] in `kotlin.time.Duration` (design notes, D23): a
     * default-bodied twin that converts and delegates to the `java.time` member above, so
     * an implementor gains it without changing. A non-finite [retention]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public suspend fun countPrunable(retention: KotlinDuration): Int =
        countPrunable(retention.toFiniteJavaDuration("retention"))

    /**
     * Deletes at most [batchSize] prunable runs (design notes, D20), oldest
     * header write first, each run in its own transaction — children first,
     * header last — and returns the honest [PruneResult] of rows actually
     * deleted. The caller repeats calls until [PruneResult.prunedRuns] is
     * below [batchSize] (a drain-aware host loop, issue #120, does the same).
     *
     * Fails with [IllegalArgumentException] on a negative [retention] or a
     * non-positive [batchSize].
     */
    public suspend fun prune(retention: Duration, batchSize: Int): PruneResult

    /**
     * [prune] with [retention] in `kotlin.time.Duration` (design notes, D23): the same
     * default-bodied twin as the [countPrunable] one — converts and delegates to the
     * `java.time` member above; a non-finite [retention] fails fast with
     * [IllegalArgumentException].
     */
    public suspend fun prune(retention: KotlinDuration, batchSize: Int): PruneResult =
        prune(retention.toFiniteJavaDuration("retention"), batchSize)
}
