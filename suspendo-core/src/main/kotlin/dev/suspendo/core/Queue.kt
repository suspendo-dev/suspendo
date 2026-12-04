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

    /**
     * Terminal dead-letter state (design notes, D18): the consumer workflow failed more
     * than [QueueSpec.maxFailures] times, or the item was explicitly dead-lettered via
     * [QueueJournal.deadLetterItem]. DEAD items hold no concurrency slot, never leave
     * [QueueJournal.queueDepth], and are surfaced for inspection via
     * [QueueJournal.listQueueItems].
     */
    DEAD,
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

    /**
     * Number of failed consumer executions recorded on the item row (issue #106).
     * Incremented by [QueueJournal.retryItem]; the deterministic workflow id never
     * encodes the attempt — a retried item resumes the same journaled workflow.
     */
    public val attempts: Int = 0,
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
 * Typed outcome of [QueueJournal.requeueItem] (issue #122) — the enum-constant style of
 * [SideEffectResolutionResult].
 */
public enum class RequeueResult {
    /** The terminal item was returned to [QueueItemStatus.PENDING] with a fresh failure budget. */
    REQUEUED,

    /** No queue item exists for the given [QueueItemId]. */
    NOT_FOUND,

    /**
     * The item is not in a requeueable terminal state: requeueing applies only to
     * `FAILED` and `DEAD` items — a `PENDING`, `RUNNING`, or `COMPLETED` item is
     * refused and its row is left unchanged.
     */
    NOT_TERMINAL,
}

/**
 * Code-declared consumer specification for a named durable queue (design notes, D18).
 *
 * Registered on [QueuePoller] so the host owns the Kotlin [handler] lambda (D1/D16/D18).
 *
 * [maxFailures] opts the queue into the failure policy (issue #106): with the default `0`,
 * a consumer workflow that exits with an unhandled failure marks its item
 * [QueueItemStatus.FAILED] immediately (no retry, unchanged 0.4 behavior). With a positive
 * cap, each failed execution increments the item's attempt counter and returns it to
 * [QueueItemStatus.PENDING] for re-claim under the same deterministic workflow id
 * (`queue:<queueName>:<itemId>` — the retried item resumes its journaled workflow); once
 * the attempts exceed [maxFailures], the item transitions to terminal
 * [QueueItemStatus.DEAD]. [retryDelay] gates how soon a retried item becomes claimable
 * again (measured on the backend's own clock), so retries never hot-loop.
 */
// LongParameterList: QueueSpec carries name, maxConcurrency, failure policy, serializer, codec, and handler per D18.
@Suppress("LongParameterList")
public class QueueSpec<T>(
    public val name: String,
    public val maxConcurrency: Int,
    public val maxFailures: Int = 0,
    public val retryDelay: Duration = Duration.ofSeconds(1),
    public val serializer: KSerializer<T>,
    public val codec: StepCodec = JsonStepCodec(),
    public val handler: suspend WorkflowContext.(T) -> Unit,
) {
    init {
        require(name.isNotBlank()) { "queue name must not be blank" }
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
        require(maxFailures >= 0) { "maxFailures must not be negative, got $maxFailures" }
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
    }
}

/** Reified factory for [QueueSpec] deriving the [KSerializer] from [T] (D7/D18). */
// LongParameterList: D18 factory signature (codec and failure policy have defaults).
@Suppress("LongParameterList")
public inline fun <reified T> QueueSpec(
    name: String,
    maxConcurrency: Int,
    maxFailures: Int = 0,
    retryDelay: Duration = Duration.ofSeconds(1),
    codec: StepCodec = JsonStepCodec(),
    noinline handler: suspend WorkflowContext.(T) -> Unit,
): QueueSpec<T> = QueueSpec(
    name = name,
    maxConcurrency = maxConcurrency,
    maxFailures = maxFailures,
    retryDelay = retryDelay,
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
// TooManyFunctions: the six D18 operations, the two issue-#106 failure-policy
// operations, the issue-#108 per-item read, and the two issue-#122 operator ops
// are the queue capability's actual surface — splitting the interface would force
// capability checks on every backend.
@Suppress("TooManyFunctions")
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
     * Returns [itemId] to [QueueItemStatus.PENDING] for re-claim after a failed consumer
     * execution (issue #106): the attempt counter is incremented, the concurrency slot is
     * released, and the item becomes claimable again once [retryDelay] has elapsed on the
     * backend's own clock. A retried item keeps its original workflow id and FIFO position
     * among newer pending items — it never jumps ahead of items enqueued before its
     * failure. No-op when the item is not currently [QueueItemStatus.RUNNING].
     */
    public suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration)

    /**
     * Transitions [itemId] to terminal [QueueItemStatus.DEAD] (issue #106): the
     * concurrency slot is released and the item stays inspectable via
     * [listQueueItems] but is never claimed again. Serves both the exhausted
     * [QueueSpec.maxFailures] cap (called by [QueuePoller]) and explicit operator
     * dead-lettering of a stuck item. No-op when the item is already
     * [QueueItemStatus.COMPLETED], [QueueItemStatus.FAILED], or [QueueItemStatus.DEAD].
     */
    public suspend fun deadLetterItem(itemId: QueueItemId)

    /**
     * Returns a terminal [QueueItemStatus.FAILED] or [QueueItemStatus.DEAD] item to
     * [QueueItemStatus.PENDING] so a consumer worker claims it again and the item
     * **resumes its journaled workflow** (issue #122) — the operator lever for a dead
     * item that [QueuePoller]'s automatic failure policy never provides.
     *
     * Semantics:
     * - Allowed only from the terminal states `FAILED` and `DEAD`: a `PENDING`,
     *   `RUNNING`, or `COMPLETED` item is refused with [RequeueResult.NOT_TERMINAL]
     *   and its row is left unchanged.
     * - The attempt counter resets to `0` — a fresh [QueueSpec.maxFailures] failure
     *   budget for the next consumer execution.
     * - The lease columns are cleared and `updated_at` is set by the backend's clock
     *   (the database clock on Postgres), so the item re-enters at the tail of the
     *   FIFO claim order `(updated_at, item_id)` — it never jumps ahead of items
     *   enqueued while it was dead.
     * - The payload and `deduplicationKey` are unchanged, so a duplicate
     *   [Suspendo.enqueue] with the same key still returns [EnqueueResult.Duplicate]
     *   while the item is live again.
     * - The deterministic workflow id `queue:<queueName>:<itemId>` is unchanged, so
     *   the next claim re-runs the same journaled workflow: completed steps are
     *   skipped (D2) and the failed step is re-executed. This holds even when the
     *   previous run-header is `FAILED` (e.g. the run was killed after
     *   dead-lettering): the queue claim path never consults the run-header, and
     *   the resumed run's first re-executed step re-opens both the step row and
     *   the header (`Journal.markRunning` — Postgres-only protocol). A header no
     *   requeue writes and no resume re-execution heals stays as-is; that is safe,
     *   because queue dispatch never reads it.
     *
     * Returns [RequeueResult.REQUEUED] once applied, [RequeueResult.NOT_FOUND] when no
     * item with [itemId] exists, or [RequeueResult.NOT_TERMINAL] when the item is not
     * in a requeueable terminal state.
     */
    public suspend fun requeueItem(itemId: QueueItemId): RequeueResult

    /**
     * Returns the number of items currently in [status] in [queueName] (issue #122) —
     * the bounded count for gauges and admin listings where [listQueueItems] would
     * materialize unbounded rows only to count them.
     */
    public suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long

    /**
     * Returns the current [QueueItemRecord] for [itemId], or `null` when no item with
     * that id exists. The per-item read primitive the caller-side wait in
     * [Suspendo.enqueueAndAwait] polls (issue #108); every lifecycle status is returned
     * as persisted, including terminal `COMPLETED` / `FAILED` / `DEAD`.
     */
    public suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord?

    /**
     * Lists persisted items in [queueName], optionally filtered by [status], ordered by
     * [QueueItemRecord.itemId] ascending — the monotonic insert order, i.e. FIFO enqueue
     * order. (The claim order is `(updated_at, item_id)` because retries and requeues
     * bump `updated_at`; the listing order stays stable across such transitions and is
     * stated explicitly as `ORDER BY item_id ASC` in every backend's SQL.)
     *
     * When [limit] is non-null, the backend returns **at most the first [limit] rows of
     * that same order**, applied inside the backend query (`LIMIT ?` on the SQL backends,
     * early loop exit on the in-memory backend) so a bounded listing never materializes
     * the unbounded result only to trim it (issue #136). A non-positive [limit] fails
     * fast with [IllegalArgumentException], naming the parameter and the offending value;
     * `null` — the default — keeps the unlimited listing exactly as before.
     */
    public suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus? = null,
        limit: Int? = null,
    ): List<QueueItemRecord>

    /** Returns the number of [QueueItemStatus.PENDING] items currently waiting in [queueName]. */
    public suspend fun queueDepth(queueName: String): Long
}
