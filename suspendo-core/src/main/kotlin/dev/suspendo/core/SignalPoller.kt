package dev.suspendo.core

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Duration
import kotlin.time.Duration as KotlinDuration

/**
 * Journal-backed signal wakeup poller (design notes, D17) — mirrors [TimerPoller]
 * (D4) with a read-only at-least-once scan loop over [SignalJournal.pollDueSignalWaits].
 *
 * Each scan reads every `WAITING` signal wait that either has a matching `PENDING`
 * signal in `suspendo_signals` or whose deadline has passed at [clock] (and database
 * `now()` on Postgres, D4/D5), then hands each ready [SignalWaitRecord] to [resume]
 * so the host re-invokes the workflow. Delivery is **at-least-once**: the scan never
 * mutates wait rows, and concurrent wakeups from multiple pollers are safe because
 * signal consumption into `RESOLVED` / `TIMED_OUT` is transactional and idempotent.
 *
 * Fails fast at construction with [UnsupportedOperationException] if [journal] does
 * not implement [SignalJournal].
 */
public class SignalPoller(
    private val journal: Journal,
    private val clock: Clock = Clock.system,
    private val scanInterval: Duration = Duration.ofSeconds(1),
    private val resume: suspend (SignalWaitRecord) -> Unit,
) {
    private val signalJournal: SignalJournal = journal as? SignalJournal
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement SignalJournal",
        )

    init {
        require(!scanInterval.isNegative && !scanInterval.isZero) {
            "scanInterval must be positive, got $scanInterval"
        }
    }

    /**
     * [SignalPoller] with [scanInterval] in `kotlin.time.Duration` (design notes, D23):
     * converts and delegates to the primary constructor. [scanInterval] is required so a call
     * omitting it stays unambiguous; a non-finite [scanInterval] fails fast with
     * [IllegalArgumentException].
     */
    public constructor(
        journal: Journal,
        clock: Clock = Clock.system,
        scanInterval: KotlinDuration,
        resume: suspend (SignalWaitRecord) -> Unit,
    ) : this(
        journal = journal,
        clock = clock,
        scanInterval = scanInterval.toFiniteJavaDuration("scanInterval"),
        resume = resume,
    )

    /**
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan every
     * [scanInterval]. A non-cancellation failure of a scan is delivered to [scope]'s
     * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174) — one
     * failed scan or a database blip never stops the poller. In a scope without a
     * handler the job fails exactly as before. Cancel the returned [Job] to stop
     * the poller ([CancellationException] always propagates).
     */
    public fun start(scope: CoroutineScope): Job = scope.launchScanLoop(scanInterval) { pollOnce() }

    /**
     * One scan: delivers every ready signal wait to [resume] in deterministic
     * `(workflowId, waitName)` order and returns the delivered records.
     */
    public suspend fun pollOnce(): List<SignalWaitRecord> {
        val ready = signalJournal.pollDueSignalWaits(clock.now())
        for (wait in ready) resume(wait)
        return ready
    }
}
