package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant

/** Monotonic identifier of one persisted durable queue item (design notes, D18). */
@JvmInline
public value class QueueItemId(public val value: Long) {
    init {
        require(value > 0L) { "queueItemId must be positive, got $value" }
    }

    override fun toString(): String = value.toString()
}

/** Deterministic workflow ID for one queue item: `queue:<queueName>:<itemId>` (D18). */
public fun queueWorkflowId(queueName: String, itemId: QueueItemId): WorkflowId =
    WorkflowId("queue:$queueName:${itemId.value}")

/** Lifecycle status of a persisted row in `suspendo_queue_items` (design notes, D18). */
public enum class QueueItemStatus {
    /** Persisted and awaiting claim by a consumer worker. */
    PENDING,

    /** Currently leased and executing as a consumer workflow. */
    RUNNING,

    /** Consumer workflow completed normally; concurrency slot released. */
    COMPLETED,

    /** Consumer workflow exited with an unhandled failure; concurrency slot released. */
    FAILED,
}

/** One persisted durable queue item from `suspendo_queue_items` (design notes, D18). */
public data class QueueItemRecord(
    public val itemId: QueueItemId,
    public val queueName: String,
    public val deduplicationKey: String?,
    public val workflowId: WorkflowId,
    public val payload: String?,
    public val status: QueueItemStatus,
    public val leasedBy: String? = null,
    public val leaseUntil: Instant? = null,
    public val enqueuedAt: Instant? = null,
)

/** Typed outcome of [Suspendo.enqueue] / [QueueJournal.enqueue] (design notes, D18). */
public sealed interface EnqueueResult {
    /** Monotonic identifier of the queued item. */
    public val itemId: QueueItemId

    /** Deterministic workflow identifier (`queue:<queueName>:<itemId>`). */
    public val workflowId: WorkflowId

    /** A new [QueueItemStatus.PENDING] item was durably inserted. */
    public data class Accepted(
        override val itemId: QueueItemId,
        override val workflowId: WorkflowId,
    ) : EnqueueResult

    /**
     * An item with the same `(queueName, deduplicationKey)` was already persisted;
     * no duplicate row was inserted and the existing item's identifiers are returned.
     */
    public data class Duplicate(
        override val itemId: QueueItemId,
        override val workflowId: WorkflowId,
    ) : EnqueueResult
}

/**
 * Code-declared consumer specification for a named durable queue (design notes, D18).
 *
 * Registered on [QueuePoller] so the host owns the Kotlin [handler] lambda (D1/D16/D18).
 */
// LongParameterList: QueueSpec carries name, maxConcurrency, serializer, codec, and handler per D18.
@Suppress("LongParameterList")
public class QueueSpec<T>(
    public val name: String,
    public val maxConcurrency: Int,
    public val serializer: KSerializer<T>,
    public val codec: StepCodec = JsonStepCodec(),
    public val handler: suspend WorkflowContext.(T) -> Unit,
) {
    init {
        require(name.isNotBlank()) { "queue name must not be blank" }
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
    }
}

/** Reified factory for [QueueSpec] deriving the [KSerializer] from [T] (D7/D18). */
// LongParameterList: D18 factory signature (codec has a default).
@Suppress("LongParameterList")
public inline fun <reified T> QueueSpec(
    name: String,
    maxConcurrency: Int,
    codec: StepCodec = JsonStepCodec(),
    noinline handler: suspend WorkflowContext.(T) -> Unit,
): QueueSpec<T> = QueueSpec(
    name = name,
    maxConcurrency = maxConcurrency,
    serializer = serializer(),
    codec = codec,
    handler = handler,
)

/**
 * Optional backend capability for durable queues with per-queue concurrency lease gates
 * (design notes, D18).
 *
 * Deliberately separate from [Journal] — the same optional-capability pattern as
 * [AdminWriteOps], [SideEffectJournal], [ScheduleJournal], and [SignalJournal].
 * Calling [Suspendo.enqueue] or constructing [QueuePoller] on a backend without this
 * interface fails fast with [UnsupportedOperationException].
 */
public interface QueueJournal {

    /**
     * Persists a new [QueueItemStatus.PENDING] item in [queueName] regardless of current
     * queue depth (backpressure is enforced strictly at dispatch, D18).
     *
     * When [deduplicationKey] is non-null and an item with the same `(queueName, deduplicationKey)`
     * already exists in any status, returns [EnqueueResult.Duplicate] with the existing item's
     * identifiers without inserting a duplicate row.
     */
    public suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String? = null,
    ): EnqueueResult

    /**
     * Atomically claims the next eligible item in [queueName] if the count of active
     * [QueueItemStatus.RUNNING] items (unexpired leases) is below [maxConcurrency].
     *
     * Adopts expired-lease `RUNNING` rows before claiming the oldest `PENDING` row in FIFO
     * order (`item_id ASC`), setting `leased_by = workerId` and `lease_until = now + leaseDuration`.
     * Returns `null` when [maxConcurrency] is saturated or no item is available.
     */
    // LongParameterList: D18 claimNextItem signature (queueName, maxConcurrency, workerId, leaseDuration).
    @Suppress("LongParameterList")
    public suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
    ): QueueItemRecord?

    /** Marks [itemId] [QueueItemStatus.COMPLETED] and releases its concurrency slot. */
    public suspend fun completeItem(itemId: QueueItemId)

    /** Marks [itemId] [QueueItemStatus.FAILED] and releases its concurrency slot. */
    public suspend fun failItem(itemId: QueueItemId)

    /**
     * Lists persisted items in [queueName], optionally filtered by [status], ordered by
     * [QueueItemRecord.itemId] ascending.
     */
    public suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus? = null,
    ): List<QueueItemRecord>

    /** Returns the number of [QueueItemStatus.PENDING] items currently waiting in [queueName]. */
    public suspend fun queueDepth(queueName: String): Long
}
