package dev.suspendo.core

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Duration
import kotlin.time.Duration as KotlinDuration

/**
 * Journal-backed timer poller (design notes, D4) — the wake-up side of a
 * durable sleep: a simple scan loop, not a scheduler framework.
 *
 * Each scan reads [Journal.pollDueTimers] at the current [clock] time and
 * hands every due [TimerRecord] to [resume], which re-invokes the workflow —
 * the host owns the workflow bodies, so resumption is a callback: the
 * resumed run replays from the top, completed steps are skipped by the
 * normal journal rules (D2), and `delayUntil` continues past its sleep
 * because the deadline has passed.
 *
 * Delivery is **at-least-once**: the poller never claims timers — a record
 * stays `SCHEDULED` until its resumed run consumes it
 * ([Journal.markTimerFired]) — so a crash between wake-up and consumption
 * re-delivers the timer on a later scan. Scans also fire late by up to one
 * [scanInterval]. Both are the documented M1 posture.
 *
 * The clock and the scan interval are injectable: production wiring passes
 * [Clock.system], tests pass a virtual clock and call [pollOnce] directly or
 * run [start] on a virtual-time scheduler — never a real sleep.
 *
 * A failing [resume] callback or a failed scan is delivered to the scope's
 * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174) —
 * without a handler in the scope the job fails. Restart/backoff policy is
 * worker lifecycle territory (D6), not this class.
 */
public class TimerPoller(
    private val journal: Journal,
    private val clock: Clock,
    private val scanInterval: Duration,
    private val resume: suspend (TimerRecord) -> Unit,
) {

    /**
     * [TimerPoller] with [scanInterval] in `kotlin.time.Duration` (design notes, D23):
     * converts and delegates to the primary constructor; a non-finite [scanInterval]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public constructor(
        journal: Journal,
        clock: Clock,
        scanInterval: KotlinDuration,
        resume: suspend (TimerRecord) -> Unit,
    ) : this(
        journal = journal,
        clock = clock,
        scanInterval = scanInterval.toFiniteJavaDuration("scanInterval"),
        resume = resume,
    )

    /**
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan
     * every [scanInterval]. The sleeps between scans are coroutine delays on
     * the scope's scheduler — with a virtual-time test scheduler they are
     * virtual. A non-cancellation failure of a scan is delivered to [scope]'s
     * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174);
     * in a scope without a handler the job fails exactly as before. Cancel the
     * returned [Job] to stop the poller ([CancellationException] always propagates).
     */
    public fun start(scope: CoroutineScope): Job = scope.launchScanLoop(scanInterval) { pollOnce() }

    /**
     * One scan: delivers every due timer to [resume] (in the deterministic
     * [Journal.pollDueTimers] order) and returns the delivered records.
     */
    public suspend fun pollOnce(): List<TimerRecord> {
        val due = journal.pollDueTimers(clock.now())
        for (timer in due) resume(timer)
        return due
    }
}
