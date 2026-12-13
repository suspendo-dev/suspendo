package dev.suspendo.core

import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration

/**
 * Guardrails bounding historical schedule backfill against unbounded tick fan-out (design notes, D16).
 *
 * Both [maxWindow] (wall-clock span between `from` and `to`) and [maxTicks] (maximum firing
 * instants inside `[from, to]`) are checked before any workflow headers are inserted so oversized
 * requests fail fast with [IllegalArgumentException].
 */
public data class BackfillBounds(
    public val maxWindow: Duration = DEFAULT_MAX_WINDOW,
    public val maxTicks: Int = DEFAULT_MAX_TICKS,
) {
    init {
        require(!maxWindow.isNegative && !maxWindow.isZero) {
            "maxWindow must be positive, got $maxWindow"
        }
        require(maxTicks > 0) {
            "maxTicks must be positive, got $maxTicks"
        }
    }

    /**
     * [BackfillBounds] with [maxWindow] in `kotlin.time.Duration` (design notes, D23): converts
     * and delegates to the primary constructor. [maxWindow] is required so `BackfillBounds()` and
     * `BackfillBounds(maxTicks = …)` stay unambiguous; a non-finite [maxWindow] fails fast with
     * [IllegalArgumentException].
     */
    public constructor(
        maxWindow: KotlinDuration,
        maxTicks: Int = DEFAULT_MAX_TICKS,
    ) : this(
        maxWindow = maxWindow.toFiniteJavaDuration("maxWindow"),
        maxTicks = maxTicks,
    )

    public companion object {
        /** Default maximum inclusive wall-clock span for one backfill request (31 days). */
        public val DEFAULT_MAX_WINDOW: Duration = Duration.ofDays(31)

        /** Default maximum number of ticks allowed inside one backfill window (1,000). */
        public const val DEFAULT_MAX_TICKS: Int = 1_000

        /** Default [BackfillBounds] (`31 days`, `1_000` ticks). */
        public val DEFAULT: BackfillBounds = BackfillBounds()
    }
}

/** Outcome of an on-demand schedule trigger ([ScheduleJournal.triggerSchedule], design notes D16). */
public sealed interface TriggerScheduleResult {

    /** The next due tick was atomically claimed and registered under [claimed]. */
    public data class Triggered(public val claimed: ClaimedSchedule) : TriggerScheduleResult

    /** No persisted schedule exists for the requested [ScheduleId]. */
    public data object NotFound : TriggerScheduleResult

    /** The schedule is in [status] rather than [ScheduleStatus.ACTIVE] and cannot be triggered. */
    public data class NotActive(public val status: ScheduleStatus) : TriggerScheduleResult

    /**
     * The schedule uses [OverlapPolicy.SKIP] and its previous run ([activeWorkflowId]) is still
     * `RUNNING`. `nextDueAt` is left untouched.
     */
    public data class OverlapSkipped(public val activeWorkflowId: WorkflowId) : TriggerScheduleResult

    /**
     * The deterministic workflow id ([workflowId]) for the next due tick already exists in the
     * journal (for example from a prior backfill); `nextDueAt` advanced past that tick.
     */
    public data class AlreadyTriggered(public val workflowId: WorkflowId) : TriggerScheduleResult
}

/**
 * Pure schedule backfill and on-demand trigger calculations shared across all [ScheduleJournal]
 * backends so bounds enforcement and tick transitions stay identical everywhere (D16).
 */
public object ScheduleOpsEvaluator {

    /**
     * Enumerates every firing instant of [spec] inside the inclusive window `[from, to]`,
     * failing fast with [IllegalArgumentException] when `from > to`, `to - from > bounds.maxWindow`,
     * or the number of ticks exceeds [BackfillBounds.maxTicks].
     */
    // LongParameterList: bounds carries a safe default so callers normally pass three arguments.
    @Suppress("LongParameterList")
    public fun ticksInWindow(
        spec: ScheduleSpec,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds = BackfillBounds.DEFAULT,
    ): List<Instant> {
        require(!from.isAfter(to)) { "backfill 'from' ($from) must not be after 'to' ($to)" }
        val span = Duration.between(from, to)
        require(span <= bounds.maxWindow) {
            "backfill window [$from, $to] ($span) exceeds maxWindow (${bounds.maxWindow})"
        }
        return when (val trigger = spec.trigger) {
            is ScheduleTrigger.OneShot ->
                if (!trigger.fireAt.isBefore(from) && !trigger.fireAt.isAfter(to)) listOf(trigger.fireAt) else emptyList()
            is ScheduleTrigger.Cron -> enumerateCronTicks(spec, from..to, bounds)
        }
    }

    /**
     * Computes the fire decision for an on-demand trigger of an [ScheduleStatus.ACTIVE] [record]
     * at [now] after overlap checks have passed.
     */
    public fun evaluateTrigger(record: ScheduleRecord, now: Instant): ScheduleClaimDecision.Fire {
        val dueAt = checkNotNull(record.nextDueAt) { "ACTIVE schedule '${record.spec.id}' has null nextDueAt" }
        val workflowId = scheduleWorkflowId(record.spec.id, dueAt)
        return when (val trigger = record.spec.trigger) {
            is ScheduleTrigger.OneShot -> ScheduleClaimDecision.Fire(
                scheduledAt = dueAt,
                workflowId = workflowId,
                nextStatus = ScheduleStatus.COMPLETED,
                nextDueAt = null,
            )
            is ScheduleTrigger.Cron -> {
                val anchor = if (dueAt.isAfter(now)) dueAt else now
                val nextDueAt = CronExpression.parse(trigger.expression).nextAfter(anchor, record.spec.zone)
                ScheduleClaimDecision.Fire(
                    scheduledAt = dueAt,
                    workflowId = workflowId,
                    nextStatus = ScheduleStatus.ACTIVE,
                    nextDueAt = nextDueAt,
                )
            }
        }
    }

    private fun enumerateCronTicks(
        spec: ScheduleSpec,
        window: ClosedRange<Instant>,
        bounds: BackfillBounds,
    ): List<Instant> {
        val cron = CronExpression.parse((spec.trigger as ScheduleTrigger.Cron).expression)
        val ticks = mutableListOf<Instant>()
        var next = cron.nextAfter(window.start.minusNanos(1), spec.zone)
        while (next != null && !next.isAfter(window.endInclusive)) {
            require(ticks.size < bounds.maxTicks) {
                "backfill window [${window.start}, ${window.endInclusive}] for schedule '${spec.id}' " +
                    "exceeds maxTicks (${bounds.maxTicks})"
            }
            ticks.add(next)
            next = cron.nextAfter(next, spec.zone)
        }
        return ticks
    }
}
