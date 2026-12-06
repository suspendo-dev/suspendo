package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Duration
import java.util.UUID

/**
 * Journal-backed durable queue poller (design notes, D18) — mirrors [SchedulePoller]'s
 * scan-loop structure, claiming items up to each [QueueSpec.maxConcurrency] lease gate
 * via [QueueJournal.claimNextItem] and executing each claimed item as a normal
 * [Suspendo.workflow] under the deterministic [WorkflowId] `queue:<queueName>:<itemId>`.
 *
 * A failed consumer workflow journals the failure-policy outcome and propagates the
 * exception (issue #106): with the default `maxFailures = 0` the item is marked
 * [QueueItemStatus.FAILED] (unchanged 0.4 behavior); under an opt-in [QueueSpec.maxFailures]
 * cap the item returns to [QueueItemStatus.PENDING] via [QueueJournal.retryItem] (attempt
 * counter incremented, re-claimable after [QueueSpec.retryDelay]) until the cap is exceeded,
 * then dead-letters to terminal [QueueItemStatus.DEAD] via [QueueJournal.deadLetterItem].
 * The deterministic workflow id never changes, so a retried item resumes its journaled
 * workflow — completed steps are skipped, not re-run. Mid-run crashes are re-adopted after
 * [leaseDuration] expires; step retries inside one execution follow D8.
 *
 * Fails fast at construction with [UnsupportedOperationException] if [journal] does not
 * implement [QueueJournal].
 */
// LongParameterList: clock, scanInterval, workerId, and leaseDuration carry production defaults.
@Suppress("LongParameterList")
public class QueuePoller(
    private val journal: Journal,
    private val queues: List<QueueSpec<*>>,
    private val workerId: String = "queue-worker-${UUID.randomUUID()}",
    private val leaseDuration: Duration = Duration.ofSeconds(30),
    private val clock: Clock = Clock.system,
    private val scanInterval: Duration = Duration.ofMillis(200),
) {
    private val queueJournal: QueueJournal = journal as? QueueJournal
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement QueueJournal",
        )

    init {
        require(workerId.isNotBlank()) { "workerId must not be blank" }
        require(!leaseDuration.isNegative && !leaseDuration.isZero) {
            "leaseDuration must be positive, got $leaseDuration"
        }
        require(!scanInterval.isNegative && !scanInterval.isZero) {
            "scanInterval must be positive, got $scanInterval"
        }
        val seen = HashSet<String>(queues.size)
        for (spec in queues) {
            require(seen.add(spec.name)) { "duplicate queue name in QueuePoller: ${spec.name}" }
        }
    }

    /**
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan every
     * [scanInterval]. A non-cancellation failure of a scan is delivered to [scope]'s
     * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174) — one
     * failing queue item or a database blip never stops the poller. In a scope
     * without a handler the job fails exactly as before. Cancel the returned [Job]
     * to stop the poller ([CancellationException] always propagates).
     */
    public fun start(scope: CoroutineScope): Job = scope.launchScanLoop(scanInterval) { pollOnce() }

    /**
     * One scan across all registered [queues]: drains claimable items up to each queue's
     * [QueueSpec.maxConcurrency] and executes each claimed item via [executeClaimed].
     * Returns all items claimed during this scan.
     */
    public suspend fun pollOnce(): List<QueueItemRecord> {
        val claimed = mutableListOf<QueueItemRecord>()
        for (spec in queues) {
            while (true) {
                val item = queueJournal.claimNextItem(
                    queueName = spec.name,
                    maxConcurrency = spec.maxConcurrency,
                    workerId = workerId,
                    leaseDuration = leaseDuration,
                    maxLaunchesPerSecond = spec.maxLaunchesPerSecond,
                ) ?: break
                claimed.add(item)
                executeClaimed(spec, item)
            }
        }
        return claimed
    }

    /**
     * Runs one already-claimed [item] inside [Suspendo.workflow] using [spec]'s codec and
     * handler, then journals the item outcome: [QueueItemStatus.COMPLETED] on success;
     * on an unhandled failure [QueueItemStatus.FAILED] (no cap), a capped retry back to
     * [QueueItemStatus.PENDING], or terminal [QueueItemStatus.DEAD] once
     * [QueueSpec.maxFailures] attempts are exceeded (issue #106). The failure is
     * rethrown in every failure branch so the calling scan aborts — the retried item
     * is re-claimed by a later scan, never hot-looped inside one.
     */
    public suspend fun <T> executeClaimed(spec: QueueSpec<T>, item: QueueItemRecord) {
        val outcome = runCatching {
            @Suppress("UNCHECKED_CAST")
            val payload: T = if (item.payload == null) {
                null as T
            } else {
                spec.codec.decode(item.payload, spec.serializer)
            }
            Suspendo.workflow(item.workflowId, journal, clock) {
                spec.handler(this, payload)
            }
        }
        outcome.fold(
            onSuccess = { queueJournal.completeItem(item.itemId) },
            onFailure = { cause ->
                when (cause) {
                    is WorkflowYieldedException -> Unit
                    is CancellationException -> throw cause
                    else -> {
                        journalFailurePolicyOutcome(spec, item)
                        throw cause
                    }
                }
            },
        )
    }

    /** Applies [spec]'s failure policy to a failed execution of [item] (issue #106). */
    private suspend fun journalFailurePolicyOutcome(spec: QueueSpec<*>, item: QueueItemRecord) {
        val attempts = item.attempts + 1
        when {
            spec.maxFailures <= 0 -> queueJournal.failItem(item.itemId)
            attempts > spec.maxFailures -> queueJournal.deadLetterItem(item.itemId)
            else -> queueJournal.retryItem(item.itemId, spec.retryDelay)
        }
    }
}
