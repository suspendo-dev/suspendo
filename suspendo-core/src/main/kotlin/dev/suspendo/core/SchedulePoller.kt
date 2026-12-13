package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration

/**
 * Journal-backed schedule poller (design notes, D16) — rides the same scan-loop
 * pattern as [TimerPoller] (D4), claiming due schedules atomically via
 * [ScheduleJournal.claimDueSchedule] so each firing mints **one** workflow run
 * across competing workers under the deterministic id `schedule:<id>:<epochSecond>`.
 *
 * The host owns the workflow bodies (D1) and passes them in [handlers] keyed by
 * [ScheduleId]. On normal completion of a scheduled run, the poller marks the
 * workflow header completed via [ScheduleJournal.finishScheduledRun] so
 * [OverlapPolicy.SKIP] unblocks subsequent ticks. A run that yields via
 * [WorkflowContext.delayUntil] ([WorkflowYieldedException]) stays `RUNNING`
 * (blocking overlapping ticks until resumed and finalized); an external
 * [CancellationException] propagates without finalizing the header (D9).
 *
 * Fails fast at construction with [UnsupportedOperationException] if [journal]
 * does not implement [ScheduleJournal].
 */
public class SchedulePoller(
    private val journal: Journal,
    private val clock: Clock = Clock.system,
    private val scanInterval: Duration = Duration.ofSeconds(1),
    private val handlers: Map<ScheduleId, suspend WorkflowContext.(Instant) -> Unit>,
) {
    private val scheduleJournal: ScheduleJournal = journal as? ScheduleJournal
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement ScheduleJournal",
        )

    init {
        require(!scanInterval.isNegative && !scanInterval.isZero) {
            "scanInterval must be positive, got $scanInterval"
        }
    }

    /**
     * [SchedulePoller] with [scanInterval] in `kotlin.time.Duration` (design notes, D23):
     * converts and delegates to the primary constructor. [scanInterval] is required so a call
     * omitting it stays unambiguous; a non-finite [scanInterval] fails fast with
     * [IllegalArgumentException].
     */
    public constructor(
        journal: Journal,
        clock: Clock = Clock.system,
        scanInterval: KotlinDuration,
        handlers: Map<ScheduleId, suspend WorkflowContext.(Instant) -> Unit>,
    ) : this(
        journal = journal,
        clock = clock,
        scanInterval = scanInterval.toFiniteJavaDuration("scanInterval"),
        handlers = handlers,
    )

    /**
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan every
     * [scanInterval]. A non-cancellation failure of a scan is delivered to [scope]'s
     * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174) — one
     * failed tick or a database blip never stops the poller. In a scope without a
     * handler the job fails exactly as before. Cancel the returned [Job] to stop
     * the poller ([CancellationException] always propagates).
     */
    public fun start(scope: CoroutineScope): Job = scope.launchScanLoop(scanInterval) { pollOnce() }

    /**
     * One scan: drains every currently due schedule via [ScheduleJournal.claimDueSchedule]
     * and invokes its registered handler inside [Suspendo.workflow]. Returns all ticks
     * claimed and dispatched during this scan.
     */
    public suspend fun pollOnce(): List<ClaimedSchedule> {
        val claimed = mutableListOf<ClaimedSchedule>()
        while (true) {
            val tick = scheduleJournal.claimDueSchedule(clock.now()) ?: break
            claimed.add(tick)
            executeClaimed(tick)
        }
        return claimed
    }

    /**
     * Claims and executes all unclaimed historical ticks of [scheduleId] inside the bounded
     * inclusive window `[from, to]` via [ScheduleJournal.backfillSchedule] (design notes, D16).
     *
     * Every claimed tick executes even when earlier ones fail (issue #178): non-cancellation
     * failures are collected across the whole window, and once all ticks have run the first
     * failure is rethrown with the later ones attached as suppressed exceptions — no claimed
     * tick is lost to a failed neighbour. A [CancellationException] still aborts the backfill
     * immediately without collecting anything.
     */
    // LongParameterList: bounds carries a safe default so callers omit it for standard windows.
    // TooGenericExceptionCaught/SwallowedException: the aggregation rule must classify any
    // tick failure — cancellation is separated from collection below (issue #178).
    @Suppress("LongParameterList", "TooGenericExceptionCaught", "SwallowedException")
    public suspend fun backfill(
        scheduleId: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds = BackfillBounds.DEFAULT,
    ): List<ClaimedSchedule> {
        val claimed = scheduleJournal.backfillSchedule(scheduleId, from, to, bounds)
        val failures = mutableListOf<Throwable>()
        for (tick in claimed) {
            try {
                executeClaimed(tick)
            } catch (cause: CancellationException) {
                throw cause
            } catch (cause: Throwable) {
                failures.add(cause)
            }
        }
        if (failures.isNotEmpty()) {
            val first = failures.first()
            failures.drop(1).forEach(first::addSuppressed)
            throw first
        }
        return claimed
    }

    /**
     * Claims and executes the next due tick of [scheduleId] immediately via
     * [ScheduleJournal.triggerSchedule] (respecting [OverlapPolicy], design notes D16).
     */
    public suspend fun triggerNow(scheduleId: ScheduleId): TriggerScheduleResult {
        val result = scheduleJournal.triggerSchedule(scheduleId, clock.now())
        if (result is TriggerScheduleResult.Triggered) {
            executeClaimed(result.claimed)
        }
        return result
    }

    /**
     * Runs one already-claimed [tick] inside [Suspendo.workflow] using its registered handler
     * and finalizes the workflow header via [ScheduleJournal.finishScheduledRun].
     *
     * Both verdict writes go through [WorkflowContext.finalizeRun] (guarded
     * replay start, D20; issue #140): a tick whose journal was pruned
     * mid-invocation aborts with [WorkflowHistoryPrunedException] instead of
     * resurrecting a header over the emptied history — the abort propagates to
     * the calling scan like any other run failure.
     */
    public suspend fun executeClaimed(tick: ClaimedSchedule) {
        val handler = checkNotNull(handlers[tick.scheduleId]) {
            "No handler registered in SchedulePoller for claimed schedule '${tick.scheduleId}'"
        }
        val outcome = runCatching {
            Suspendo.workflow(tick.workflowId, journal, clock) {
                runTickBody(tick, handler)
            }
        }
        outcome.fold(
            onSuccess = { },
            onFailure = { cause ->
                when (cause) {
                    // The durable wait is pending — the wake-up re-invokes the tick later.
                    is WorkflowYieldedException -> Unit
                    else -> throw cause
                }
            },
        )
    }

    /**
     * Runs one tick's handler and journals its terminal verdict behind the
     * guarded finalization (D20; issue #140): success finalizes COMPLETED; a
     * yielded tick (asleep), a cancelled tick (unfinished), or a pruned-tick
     * abort (final — no further writes) rethrows without a verdict; any other
     * failure finalizes FAILED and rethrows the original cause. The FAILED
     * verdict is reserved for handler failures (issue #243 finding 2): the
     * success-verdict write runs outside the handler's catch, so a verdict
     * write that itself fails surfaces as its own failure instead of being
     * reclassified as a failed tick.
     */
    // TooGenericExceptionCaught: the tick's failure policy must classify any run
    // failure — the specific kinds are separated in the when below.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun WorkflowContext.runTickBody(
        tick: ClaimedSchedule,
        handler: suspend WorkflowContext.(Instant) -> Unit,
    ) {
        try {
            handler(tick.scheduledAt)
        } catch (cause: Throwable) {
            when (cause) {
                is WorkflowHistoryPrunedException, is WorkflowYieldedException, is CancellationException -> throw cause
                else -> {
                    finalizeRun { scheduleJournal.finishScheduledRun(tick.workflowId, completed = false) }
                    throw cause
                }
            }
        }
        finalizeRun { scheduleJournal.finishScheduledRun(tick.workflowId, completed = true) }
    }
}
