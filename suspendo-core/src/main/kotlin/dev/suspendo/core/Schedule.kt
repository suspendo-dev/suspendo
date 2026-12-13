package dev.suspendo.core

import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.time.Duration as KotlinDuration

/** Identifies one logical schedule across application restarts (design notes, D16). */
@JvmInline
public value class ScheduleId(public val value: String) {
    init {
        require(value.isNotBlank()) { "scheduleId must not be blank" }
    }

    override fun toString(): String = value
}

/**
 * Trigger definition for a scheduled workflow (design notes, D16).
 *
 * - [Cron]: standard 5-field cron expression (`minute hour day-of-month month day-of-week`).
 * - [OneShot]: fires once at [OneShot.fireAt], then transitions the schedule to [ScheduleStatus.COMPLETED].
 */
public sealed interface ScheduleTrigger {

    /**
     * Standard 5-field cron expression evaluated via [CronExpression] in the schedule's
     * [ScheduleSpec.zone]. Validated eagerly at construction.
     */
    public data class Cron(public val expression: String) : ScheduleTrigger {
        init {
            CronExpression.parse(expression)
        }
    }

    /** Fires once at [fireAt], then marks the schedule [ScheduleStatus.COMPLETED]. */
    public data class OneShot(public val fireAt: Instant) : ScheduleTrigger
}

/** Policy governing a schedule tick when its previous run is still running (design notes, D16). */
public enum class OverlapPolicy {
    /** Default: skip the new tick and advance `nextDueAt` while the previous run is still `RUNNING`. */
    SKIP,

    /** Allow concurrent runs from the same schedule without waiting for the previous tick to finish. */
    ALLOW,
}

/** Policy governing schedule ticks missed during downtime (design notes, D16). */
public sealed interface MissedRunPolicy {
    /**
     * Default: skip missed ticks and advance `nextDueAt` to the first tick after `now`,
     * avoiding post-outage thundering herds.
     */
    public data object SkipMissed : MissedRunPolicy

    /**
     * Opt-in bounded catchup: fire at most one run for the latest missed tick if it falls
     * within [catchupWindow] of `now`, then advance `nextDueAt` past `now`.
     */
    public data class FireOnceLatest(public val catchupWindow: Duration) : MissedRunPolicy {
        init {
            require(!catchupWindow.isNegative && !catchupWindow.isZero) {
                "catchupWindow must be positive, got $catchupWindow"
            }
        }

        /**
         * [FireOnceLatest] with [catchupWindow] in `kotlin.time.Duration` (design notes, D23):
         * converts and delegates to the primary constructor; a non-finite [catchupWindow]
         * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
         */
        public constructor(catchupWindow: KotlinDuration) : this(
            catchupWindow.toFiniteJavaDuration("catchupWindow"),
        )
    }

    public companion object {
        /** Alias for [SkipMissed] matching the D16 design notes naming. */
        public val SKIP_MISSED: MissedRunPolicy = SkipMissed
    }
}

/** Lifecycle status of a persisted schedule (design notes, D16). */
public enum class ScheduleStatus {
    /** Eligible for polling and firing when [ScheduleRecord.nextDueAt] is reached. */
    ACTIVE,

    /** Stopped until resumed; future ticks do not fire while already-started runs continue. */
    PAUSED,

    /** Terminal status for a [ScheduleTrigger.OneShot] schedule after its fire or skip. */
    COMPLETED,
}

/**
 * Code-declared specification of a scheduled workflow (design notes, D16).
 *
 * Pure data so startup reconciliation ([Suspendo.applySchedules]) compares specs
 * deterministically across restarts.
 */
public data class ScheduleSpec(
    public val id: ScheduleId,
    public val trigger: ScheduleTrigger,
    public val zone: ZoneId = ZoneOffset.UTC,
    public val overlap: OverlapPolicy = OverlapPolicy.SKIP,
    public val missedRun: MissedRunPolicy = MissedRunPolicy.SkipMissed,
)

/** Persisted state of one schedule row (design notes, D16). */
public data class ScheduleRecord(
    public val spec: ScheduleSpec,
    public val status: ScheduleStatus,
    public val nextDueAt: Instant?,
    public val lastFiredAt: Instant? = null,
    public val activeWorkflowId: WorkflowId? = null,
)

/**
 * One schedule tick atomically claimed by [ScheduleJournal.claimDueSchedule] (design notes, D16).
 *
 * [workflowId] is deterministic (`schedule:<scheduleId>:<scheduledAt.epochSecond>`) so
 * competing workers can never mint two runs for the same firing.
 */
public data class ClaimedSchedule(
    public val scheduleId: ScheduleId,
    public val workflowId: WorkflowId,
    public val scheduledAt: Instant,
)

/** Deterministic workflow ID for one schedule firing: `schedule:<id>:<epochSecond>` (D16). */
public fun scheduleWorkflowId(scheduleId: ScheduleId, scheduledAt: Instant): WorkflowId =
    WorkflowId("schedule:${scheduleId.value}:${scheduledAt.epochSecond}")

/**
 * Optional backend capability for scheduled workflows (design notes, D16).
 *
 * Deliberately separate from [Journal] — the same optional-capability pattern as
 * [AdminWriteOps], [RunListing], [StepStatusCounts], and [SideEffectJournal].
 * Calling [Suspendo.applySchedules] or constructing [SchedulePoller] on a backend
 * without this interface fails fast with [UnsupportedOperationException].
 */
// TooManyFunctions: the D16 schedule protocol requires reconcile, lookup, list,
// pause, resume, delete, atomic claim, run-completion tracking, backfill, and trigger (10 operations).
@Suppress("TooManyFunctions")
public interface ScheduleJournal {

    /**
     * Reconciles [spec] at [now] atomically: creates a new [ScheduleStatus.ACTIVE] row if
     * absent, preserves persisted state if unchanged, or updates the spec and recomputes
     * `nextDueAt` when trigger or zone changed.
     */
    public suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord

    /** Returns the persisted schedule record for [id], or `null` if absent. */
    public suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord?

    /** Returns all persisted schedules ordered by [ScheduleId.value] ascending. */
    public suspend fun listSchedules(): List<ScheduleRecord>

    /**
     * Pauses an [ScheduleStatus.ACTIVE] schedule so future ticks do not fire. Never
     * touches already-started runs. Returns `true` if the schedule transitioned to `PAUSED`.
     */
    public suspend fun pauseSchedule(id: ScheduleId): Boolean

    /**
     * Resumes a [ScheduleStatus.PAUSED] schedule back to [ScheduleStatus.ACTIVE], recomputing
     * `nextDueAt` from [now] for cron triggers. Returns `true` if resumed.
     */
    public suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean

    /**
     * Deletes the schedule row so no future ticks fire. Never touches already-started runs.
     * Returns `true` if a row was deleted.
     */
    public suspend fun deleteSchedule(id: ScheduleId): Boolean

    /**
     * Atomically claims the next due [ScheduleStatus.ACTIVE] schedule at [now], applying
     * overlap and missed-run policies, advancing `nextDueAt` (or completing a one-shot),
     * and registering the deterministic workflow header before returning [ClaimedSchedule].
     *
     * Returns `null` when no due schedule produces a firing.
     */
    public suspend fun claimDueSchedule(now: Instant): ClaimedSchedule?

    /**
     * Records that the scheduled workflow run [workflowId] has reached a terminal state
     * (`COMPLETED` when [completed] is `true`, `FAILED` otherwise), unblocking
     * [OverlapPolicy.SKIP] for subsequent ticks.
     */
    public suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean = true)

    /**
     * Claims all unclaimed historical ticks of [id] inside the inclusive window `[from, to]`,
     * bounded by [bounds] (`maxWindow` and `maxTicks`, design notes D16).
     *
     * Registers each tick's deterministic `schedule:<id>:<epochSecond>` workflow header with
     * insert-if-absent semantics so ticks already started, completed, or failed are naturally
     * deduplicated across retries and competing workers. Leaves the schedule row's `nextDueAt`
     * and `status` untouched. Throws [IllegalArgumentException] if [id] is unknown or the
     * window violates [bounds] (before writing any rows).
     */
    // LongParameterList: bounds carries a safe default so callers omit it for standard windows.
    @Suppress("LongParameterList")
    public suspend fun backfillSchedule(
        id: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds = BackfillBounds.DEFAULT,
    ): List<ClaimedSchedule>

    /**
     * Atomically claims the next due tick of [id] immediately at [now] without waiting for
     * `nextDueAt` to elapse (design notes, D16), respecting [OverlapPolicy].
     */
    public suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult
}

/** Outcome of evaluating a due [ScheduleRecord] inside a backend claim transaction (D16). */
public sealed interface ScheduleClaimDecision {

    /** Do not start a run; advance the schedule to [nextStatus] and [nextDueAt]. */
    public data class Skip(
        public val nextStatus: ScheduleStatus,
        public val nextDueAt: Instant?,
    ) : ScheduleClaimDecision

    /** Start a run for [scheduledAt] under [workflowId] and advance to [nextStatus] / [nextDueAt]. */
    public data class Fire(
        public val scheduledAt: Instant,
        public val workflowId: WorkflowId,
        public val nextStatus: ScheduleStatus,
        public val nextDueAt: Instant?,
    ) : ScheduleClaimDecision
}

/**
 * Pure schedule-state transitions shared across [ScheduleJournal] backends so startup
 * reconciliation, resume, overlap, and missed-run math stay identical everywhere (D16).
 */
public object ScheduleEvaluator {

    /** Computes the initial or reconciled [ScheduleRecord] for [spec] at [now]. */
    public fun reconcile(existing: ScheduleRecord?, spec: ScheduleSpec, now: Instant): ScheduleRecord = when {
        existing == null -> ScheduleRecord(spec = spec, status = ScheduleStatus.ACTIVE, nextDueAt = initialDueAt(spec, now))
        existing.spec == spec -> existing
        existing.spec.trigger == spec.trigger && existing.spec.zone == spec.zone -> existing.copy(spec = spec)
        else -> {
            val nextStatus = if (existing.status == ScheduleStatus.PAUSED) ScheduleStatus.PAUSED else ScheduleStatus.ACTIVE
            existing.copy(spec = spec, status = nextStatus, nextDueAt = initialDueAt(spec, now))
        }
    }

    /** Transitions a [ScheduleStatus.PAUSED] record back to [ScheduleStatus.ACTIVE] at [now]. */
    public fun resume(existing: ScheduleRecord, now: Instant): ScheduleRecord =
        existing.copy(status = ScheduleStatus.ACTIVE, nextDueAt = initialDueAt(existing.spec, now))

    /** Evaluates one due [ScheduleStatus.ACTIVE] record at [now] given whether its active run is still `RUNNING`. */
    public fun evaluateClaim(
        record: ScheduleRecord,
        now: Instant,
        activeRunStillRunning: Boolean,
    ): ScheduleClaimDecision {
        val dueAt = checkNotNull(record.nextDueAt) { "ACTIVE schedule '${record.spec.id}' has null nextDueAt" }
        return when (val trigger = record.spec.trigger) {
            is ScheduleTrigger.OneShot -> evaluateOneShot(record, now, activeRunStillRunning)
            is ScheduleTrigger.Cron -> {
                val ctx = CronClaimContext(record, CronExpression.parse(trigger.expression), dueAt, now)
                evaluateCron(ctx, activeRunStillRunning)
            }
        }
    }

    private fun evaluateOneShot(
        record: ScheduleRecord,
        now: Instant,
        activeRunStillRunning: Boolean,
    ): ScheduleClaimDecision {
        val dueAt = checkNotNull(record.nextDueAt) { "ACTIVE schedule '${record.spec.id}' has null nextDueAt" }
        if (record.spec.overlap == OverlapPolicy.SKIP && activeRunStillRunning) {
            return ScheduleClaimDecision.Skip(ScheduleStatus.COMPLETED, null)
        }
        val withinWindow = when (val policy = record.spec.missedRun) {
            is MissedRunPolicy.SkipMissed -> true
            is MissedRunPolicy.FireOnceLatest -> Duration.between(dueAt, now) <= policy.catchupWindow
        }
        return if (withinWindow) {
            ScheduleClaimDecision.Fire(
                scheduledAt = dueAt,
                workflowId = scheduleWorkflowId(record.spec.id, dueAt),
                nextStatus = ScheduleStatus.COMPLETED,
                nextDueAt = null,
            )
        } else {
            ScheduleClaimDecision.Skip(ScheduleStatus.COMPLETED, null)
        }
    }

    private fun evaluateCron(ctx: CronClaimContext, activeRunStillRunning: Boolean): ScheduleClaimDecision {
        val nextAfterNow = ctx.cron.nextAfter(ctx.now, ctx.record.spec.zone)
        if (ctx.record.spec.overlap == OverlapPolicy.SKIP && activeRunStillRunning) {
            return ScheduleClaimDecision.Skip(ScheduleStatus.ACTIVE, nextAfterNow)
        }
        return when (val policy = ctx.record.spec.missedRun) {
            is MissedRunPolicy.SkipMissed -> evaluateCronSkipMissed(ctx, nextAfterNow)
            is MissedRunPolicy.FireOnceLatest -> evaluateCronFireLatest(ctx, nextAfterNow, policy)
        }
    }

    private fun evaluateCronSkipMissed(ctx: CronClaimContext, nextAfterNow: Instant?): ScheduleClaimDecision {
        val secondTick = ctx.cron.nextAfter(ctx.dueAt, ctx.record.spec.zone)
        val missedMultiple = secondTick != null && !secondTick.isAfter(ctx.now)
        return if (missedMultiple) {
            ScheduleClaimDecision.Skip(ScheduleStatus.ACTIVE, nextAfterNow)
        } else {
            ScheduleClaimDecision.Fire(
                scheduledAt = ctx.dueAt,
                workflowId = scheduleWorkflowId(ctx.record.spec.id, ctx.dueAt),
                nextStatus = ScheduleStatus.ACTIVE,
                nextDueAt = secondTick,
            )
        }
    }

    private fun evaluateCronFireLatest(
        ctx: CronClaimContext,
        nextAfterNow: Instant?,
        policy: MissedRunPolicy.FireOnceLatest,
    ): ScheduleClaimDecision {
        val prev = ctx.cron.previousOrEqual(ctx.now, ctx.record.spec.zone)
        val latestDue = if (prev != null && !prev.isBefore(ctx.dueAt)) prev else ctx.dueAt
        return if (Duration.between(latestDue, ctx.now) <= policy.catchupWindow) {
            ScheduleClaimDecision.Fire(
                scheduledAt = latestDue,
                workflowId = scheduleWorkflowId(ctx.record.spec.id, latestDue),
                nextStatus = ScheduleStatus.ACTIVE,
                nextDueAt = nextAfterNow,
            )
        } else {
            ScheduleClaimDecision.Skip(ScheduleStatus.ACTIVE, nextAfterNow)
        }
    }

    private fun initialDueAt(spec: ScheduleSpec, now: Instant): Instant = when (val trigger = spec.trigger) {
        is ScheduleTrigger.OneShot -> trigger.fireAt
        is ScheduleTrigger.Cron -> CronExpression.parse(trigger.expression).nextAfter(now, spec.zone)
            ?: throw IllegalArgumentException(
                "Cron expression '${trigger.expression}' in zone '${spec.zone}' has no upcoming firing time",
            )
    }
}

private data class CronClaimContext(
    val record: ScheduleRecord,
    val cron: CronExpression,
    val dueAt: Instant,
    val now: Instant,
)
