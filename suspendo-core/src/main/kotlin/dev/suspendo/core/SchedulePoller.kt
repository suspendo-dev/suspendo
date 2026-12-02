package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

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
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan every
     * [scanInterval]. Cancel the returned [Job] to stop the poller.
     */
    public fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            pollOnce()
            delay(scanInterval.toKotlinDuration())
        }
    }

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
            runTick(tick)
        }
        return claimed
    }

    private suspend fun runTick(tick: ClaimedSchedule) {
        val handler = checkNotNull(handlers[tick.scheduleId]) {
            "No handler registered in SchedulePoller for claimed schedule '${tick.scheduleId}'"
        }
        val outcome = runCatching {
            Suspendo.workflow(tick.workflowId, journal, clock) {
                handler(tick.scheduledAt)
            }
        }
        outcome.fold(
            onSuccess = { scheduleJournal.finishScheduledRun(tick.workflowId, completed = true) },
            onFailure = { cause ->
                when (cause) {
                    is WorkflowYieldedException -> Unit
                    is CancellationException -> throw cause
                    else -> {
                        scheduleJournal.finishScheduledRun(tick.workflowId, completed = false)
                        throw cause
                    }
                }
            },
        )
    }
}
