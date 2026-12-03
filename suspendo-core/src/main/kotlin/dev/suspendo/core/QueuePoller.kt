package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.util.UUID
import kotlin.time.toKotlinDuration

/**
 * Journal-backed durable queue poller (design notes, D18) — mirrors [SchedulePoller]'s
 * scan-loop structure, claiming items up to each [QueueSpec.maxConcurrency] lease gate
 * via [QueueJournal.claimNextItem] and executing each claimed item as a normal
 * [Suspendo.workflow] under the deterministic [WorkflowId] `queue:<queueName>:<itemId>`.
 *
 * A failed consumer workflow marks its queue item [QueueItemStatus.FAILED] (releasing the
 * concurrency slot) and propagates the failure — no queue-level dead-letter or retry in 0.x
 * (step retries follow D8; mid-run crashes are re-adopted after [leaseDuration] expires).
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
     * [scanInterval]. Cancel the returned [Job] to stop the poller.
     */
    public fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            pollOnce()
            delay(scanInterval.toKotlinDuration())
        }
    }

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
                ) ?: break
                claimed.add(item)
                executeClaimed(spec, item)
            }
        }
        return claimed
    }

    /**
     * Runs one already-claimed [item] inside [Suspendo.workflow] using [spec]'s codec and
     * handler, then marks the item [QueueItemStatus.COMPLETED] or [QueueItemStatus.FAILED].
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
                        queueJournal.failItem(item.itemId)
                        throw cause
                    }
                }
            },
        )
    }
}
