package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toKotlinDuration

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

/** The D18 queue workflow-id prefix shared by the id builder and its parser. */
private const val QUEUE_WORKFLOW_ID_PREFIX = "queue:"

/**
 * The documented default yield-park cadence (issue #216): how long a parked
 * item waits before it re-claims after its handler ended in a durable wait —
 * the replay-cadence trade-off the queues page documents (a shorter cadence
 * resolves waits sooner at a higher replay cost; completed steps always skip
 * for free).
 */
public val DEFAULT_YIELD_RETRY_DELAY: Duration = Duration.ofSeconds(1)

/**
 * Best-effort inverse of [queueWorkflowId]: extracts the originating
 * [QueueItemId] from a documented D18 queue workflow id
 * (`queue:<queueName>:<itemId>`), or `null` when [workflowId] is not a queue
 * workflow id or its last segment is not a positive item id. The parse runs
 * **from the end** — queue names may themselves contain colons, so everything
 * between the leading `queue:` and the last colon is the queue name.
 */
public fun queueItemIdFromWorkflowId(workflowId: WorkflowId): QueueItemId? {
    if (!workflowId.value.startsWith(QUEUE_WORKFLOW_ID_PREFIX)) return null
    val lastColon = workflowId.value.lastIndexOf(':')
    if (lastColon < QUEUE_WORKFLOW_ID_PREFIX.length) return null // "queue:5" — no name/id split
    return workflowId.value.substring(lastColon + 1).toLongOrNull()?.let { itemId ->
        runCatching { QueueItemId(itemId) }.getOrNull()
    }
}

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

    /**
     * Producer-assigned dispatch priority (design notes, D22; issue #167). Higher
     * wins; equal values fall back to the unchanged FIFO order. Written once at
     * enqueue and never modified — retries and requeues keep it.
     */
    public val priority: Int = 0,

    /**
     * When the item was last claimed by [QueueJournal.claimNextItem] (design notes,
     * D22; issue #167) — written by the lease update on every launch (fresh claim,
     * retry re-claim, expired-lease adoption) and never cleared. The rate-limit
     * trailing window counts these instants; `null` on an item that was never
     * claimed.
     */
    public val claimedAt: Instant? = null,
)

/**
 * Typed outcome of [Suspendo.enqueue] / [QueueJournal.enqueue] (design notes, D18).
 *
 * **Source break in the queue-controls slice (design notes, D22; issue #167):**
 * [itemId] and [workflowId] moved from this interface onto [Accepted] and
 * [Duplicate], and the new [Refused] case was added — a refused enqueue has
 * neither an item nor a workflow. Callers that ignore the result or match
 * non-exhaustively still compile; exhaustive `when`s over [EnqueueResult] gain a
 * required [Refused] branch, and direct `result.itemId` reads must match
 * [Accepted] / [Duplicate] first. Both are compile-time, never silent.
 */
public sealed interface EnqueueResult {
    /** A new [QueueItemStatus.PENDING] item was durably inserted. */
    public data class Accepted(
        public val itemId: QueueItemId,
        public val workflowId: WorkflowId,
    ) : EnqueueResult

    /**
     * An item with the same `(queueName, deduplicationKey)` was already persisted;
     * no duplicate row was inserted and the existing item's identifiers are returned.
     */
    public data class Duplicate(
        public val itemId: QueueItemId,
        public val workflowId: WorkflowId,
    ) : EnqueueResult

    /**
     * The enqueue was refused because [queueName]'s [QueueJournal.enqueue] call
     * declared [maxDepth] and the queue already held [currentDepth]
     * [QueueItemStatus.PENDING] items (design notes, D22; issue #167) — no row was
     * inserted, so there is no item to await or inspect. [currentDepth] is the
     * count read under the per-queue lock inside the refusing transaction.
     */
    public data class Refused(
        public val queueName: String,
        public val maxDepth: Long,
        public val currentDepth: Long,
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
 *
 * [maxLaunchesPerSecond] opts the queue into dispatch rate limiting (design notes,
 * D22; issue #167): [QueueJournal.claimNextItem] refuses to claim while the count of
 * items launched in the trailing one-second window (the rows' [QueueItemRecord.claimedAt],
 * written by the backend clock on every launch) has reached the limit. The window is
 * judged on the backend's own clock inside the per-queue claim transaction, so the
 * budget is global across workers on one journal database and survives restarts.
 * `null` — the default — keeps the unlimited dispatch exactly as before.
 *
 * [yieldRetryDelay] gates how soon a **parked** item re-claims after its handler
 * ended in a durable wait (issue #216): a yielding handler parks its item PENDING
 * via [QueueJournal.parkItem] — no attempt increment, no [maxFailures]
 * consultation — and the item re-claims on this cadence until the wait resolves,
 * with journaled progress replaying for free (completed steps skip; a not-yet-due
 * timer parks again). It is deliberately separate from [retryDelay]: a
 * failure-retry backoff (flaky dependency) is unrelated to a yield-park cadence
 * (durable wait replay), and the two must not conflate. The default is 1 s, and it
 * must be strictly positive — a zero cadence would make the scan loop re-claim the
 * parked item forever (a park releases its concurrency slot and returns normally,
 * so nothing aborts the scan the way a failure does).
 */
// LongParameterList: QueueSpec carries name, maxConcurrency, failure policy, rate limit,
// yield-park cadence, serializer, codec, and handler per D18/D22.
@Suppress("LongParameterList")
public class QueueSpec<T>(
    public val name: String,
    public val maxConcurrency: Int,
    public val maxFailures: Int = 0,
    public val retryDelay: Duration = Duration.ofSeconds(1),
    public val maxLaunchesPerSecond: Int? = null,
    public val yieldRetryDelay: Duration = DEFAULT_YIELD_RETRY_DELAY,
    public val serializer: KSerializer<T>,
    public val codec: StepCodec = JsonStepCodec(),
    public val handler: suspend WorkflowContext.(T) -> Unit,
) {
    init {
        require(name.isNotBlank()) { "queue name must not be blank" }
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
        require(maxFailures >= 0) { "maxFailures must not be negative, got $maxFailures" }
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        require(maxLaunchesPerSecond == null || maxLaunchesPerSecond > 0) {
            "maxLaunchesPerSecond must be positive when given, got $maxLaunchesPerSecond"
        }
        require(!yieldRetryDelay.isNegative && !yieldRetryDelay.isZero) {
            "yieldRetryDelay must be strictly positive, got $yieldRetryDelay"
        }
    }

    /**
     * [QueueSpec] with [retryDelay] (and optional [yieldRetryDelay]) in `kotlin.time.Duration`
     * (design notes, D23): converts and delegates to the primary constructor. [retryDelay] is
     * required so a call omitting both durations stays unambiguous; a non-finite duration fails
     * fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // mirrors the primary constructor's D18/D22 parameter list
    public constructor(
        name: String,
        maxConcurrency: Int,
        maxFailures: Int = 0,
        retryDelay: KotlinDuration,
        maxLaunchesPerSecond: Int? = null,
        yieldRetryDelay: KotlinDuration = DEFAULT_YIELD_RETRY_DELAY.toKotlinDuration(),
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
        handler: suspend WorkflowContext.(T) -> Unit,
    ) : this(
        name = name,
        maxConcurrency = maxConcurrency,
        maxFailures = maxFailures,
        retryDelay = retryDelay.toFiniteJavaDuration("retryDelay"),
        maxLaunchesPerSecond = maxLaunchesPerSecond,
        yieldRetryDelay = yieldRetryDelay.toFiniteJavaDuration("yieldRetryDelay"),
        serializer = serializer,
        codec = codec,
        handler = handler,
    )

    /**
     * [QueueSpec] with [yieldRetryDelay] in `kotlin.time.Duration` (design notes, D23), keeping
     * the default 1 s [retryDelay]: converts and delegates to the primary constructor; a
     * non-finite [yieldRetryDelay] fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // mirrors the primary constructor's D18/D22 parameter list
    public constructor(
        name: String,
        maxConcurrency: Int,
        maxFailures: Int = 0,
        maxLaunchesPerSecond: Int? = null,
        yieldRetryDelay: KotlinDuration,
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
        handler: suspend WorkflowContext.(T) -> Unit,
    ) : this(
        name = name,
        maxConcurrency = maxConcurrency,
        maxFailures = maxFailures,
        maxLaunchesPerSecond = maxLaunchesPerSecond,
        yieldRetryDelay = yieldRetryDelay.toFiniteJavaDuration("yieldRetryDelay"),
        serializer = serializer,
        codec = codec,
        handler = handler,
    )
}

/** Reified factory for [QueueSpec] deriving the [KSerializer] from [T] (D7/D18). */
// LongParameterList: D18/D22 factory signature (codec, failure policy, rate limit, and yield-park cadence have defaults).
@Suppress("LongParameterList")
public inline fun <reified T> QueueSpec(
    name: String,
    maxConcurrency: Int,
    maxFailures: Int = 0,
    retryDelay: Duration = Duration.ofSeconds(1),
    maxLaunchesPerSecond: Int? = null,
    yieldRetryDelay: Duration = DEFAULT_YIELD_RETRY_DELAY,
    codec: StepCodec = JsonStepCodec(),
    noinline handler: suspend WorkflowContext.(T) -> Unit,
): QueueSpec<T> = QueueSpec(
    name = name,
    maxConcurrency = maxConcurrency,
    maxFailures = maxFailures,
    retryDelay = retryDelay,
    maxLaunchesPerSecond = maxLaunchesPerSecond,
    yieldRetryDelay = yieldRetryDelay,
    serializer = serializer(),
    codec = codec,
    handler = handler,
)

/**
 * Reified [QueueSpec] factory with [retryDelay] (and optional [yieldRetryDelay]) in
 * `kotlin.time.Duration` (design notes, D23); [retryDelay] is required so calls omitting both
 * durations stay unambiguous, and non-finite durations fail fast with [IllegalArgumentException].
 */
@Suppress("LongParameterList") // mirrors the java.time reified factory above
public inline fun <reified T> QueueSpec(
    name: String,
    maxConcurrency: Int,
    maxFailures: Int = 0,
    retryDelay: KotlinDuration,
    maxLaunchesPerSecond: Int? = null,
    yieldRetryDelay: KotlinDuration = DEFAULT_YIELD_RETRY_DELAY.toKotlinDuration(),
    codec: StepCodec = JsonStepCodec(),
    noinline handler: suspend WorkflowContext.(T) -> Unit,
): QueueSpec<T> = QueueSpec(
    name, maxConcurrency, maxFailures, retryDelay, maxLaunchesPerSecond, yieldRetryDelay,
    serializer(), codec, handler,
)

/**
 * Reified [QueueSpec] factory with [yieldRetryDelay] in `kotlin.time.Duration` (design notes,
 * D23), keeping the default 1 s [retryDelay]; a non-finite [yieldRetryDelay] fails fast with
 * [IllegalArgumentException].
 */
@Suppress("LongParameterList") // mirrors the java.time reified factory above
public inline fun <reified T> QueueSpec(
    name: String,
    maxConcurrency: Int,
    maxFailures: Int = 0,
    maxLaunchesPerSecond: Int? = null,
    yieldRetryDelay: KotlinDuration,
    codec: StepCodec = JsonStepCodec(),
    noinline handler: suspend WorkflowContext.(T) -> Unit,
): QueueSpec<T> = QueueSpec(
    name, maxConcurrency, maxFailures, maxLaunchesPerSecond, yieldRetryDelay,
    serializer(), codec, handler,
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
// operations, the issue-#216 park and run-header verdict writes, the issue-#108
// per-item read, the two issue-#122 operator ops, and the three issue-#291
// pause-gate ops are the queue capability's actual surface — splitting the
// interface would force capability checks on every backend.
// The issue-#252/#253 `kotlin.time.Duration` twins ride on the same rationale.
@Suppress("TooManyFunctions")
public interface QueueJournal {

    /**
     * Persists a new [QueueItemStatus.PENDING] item in [queueName], unless [maxDepth]
     * is given and the queue's PENDING count (`queueDepth`'s definition) has already
     * reached it — then returns [EnqueueResult.Refused] and inserts nothing (design
     * notes, D22; issue #167). The count-then-insert is atomic: on the SQL backends it
     * runs inside the per-queue claim lock, so racing enqueues cannot overshoot the
     * boundary. `null` — the default — keeps the unbounded enqueue exactly as before.
     *
     * [priority] is the producer-assigned dispatch priority (any `Int`; higher wins,
     * design notes D22): the claim order's leading term is `priority DESC`, with equal
     * values falling back to the unchanged FIFO order. It is written once here and
     * never modified by retries or requeues.
     *
     * When [deduplicationKey] is non-null and an item with the same `(queueName, deduplicationKey)`
     * already exists in any status, returns [EnqueueResult.Duplicate] with the existing item's
     * identifiers without inserting a duplicate row (checked before the depth gate: work
     * that already sits in the queue is not refused by it).
     */
    // LongParameterList: the D22 enqueue signature (queueName, payload, deduplicationKey, priority, maxDepth).
    @Suppress("LongParameterList")
    public suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
    ): EnqueueResult

    /**
     * Atomically claims the next eligible item in [queueName] if the count of active
     * [QueueItemStatus.RUNNING] items (unexpired leases) is below [maxConcurrency].
     *
     * Adopts expired-lease `RUNNING` rows before claiming the next `PENDING` row in the
     * D22 claim order `priority DESC, updated_at ASC, fresh-before-retried, item_id ASC`
     * (degenerating to the exact pre-D22 FIFO order when every row has priority `0`),
     * setting `leased_by = workerId`, `lease_until = now + leaseDuration`, and
     * `claimed_at = now()` on the claimed row — every launch writes it (fresh claim,
     * retry re-claim, expired-lease adoption).
     * Returns `null` when [maxConcurrency] is saturated, when [maxLaunchesPerSecond] is
     * given and the trailing one-second launch window has reached the limit (judged on
     * the backend's own clock inside this transaction — global across workers on one
     * journal database, restart-proof), or no item is available.
     */
    // LongParameterList: D22 claimNextItem signature (queueName, maxConcurrency, workerId, leaseDuration, maxLaunchesPerSecond).
    @Suppress("LongParameterList")
    public suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int? = null,
    ): QueueItemRecord?

    /**
     * [claimNextItem] with [leaseDuration] in `kotlin.time.Duration` (design notes, D23): a
     * default-bodied twin that converts and delegates to the `java.time` member above, so an
     * implementor gains it without changing. A non-finite [leaseDuration]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // mirrors the java.time claimNextItem signature above
    public suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: KotlinDuration,
        maxLaunchesPerSecond: Int? = null,
    ): QueueItemRecord? = claimNextItem(
        queueName = queueName,
        maxConcurrency = maxConcurrency,
        workerId = workerId,
        leaseDuration = leaseDuration.toFiniteJavaDuration("leaseDuration"),
        maxLaunchesPerSecond = maxLaunchesPerSecond,
    )

    /**
     * Marks [itemId] [QueueItemStatus.COMPLETED] and releases its concurrency slot.
     * A no-op when the item is already terminal (`COMPLETED`, `FAILED`, `DEAD`): a
     * stale consumer verdict never overwrites a terminal verdict (issue #243) —
     * mirroring the guard every other queue-item verdict write carries.
     */
    public suspend fun completeItem(itemId: QueueItemId)

    /**
     * Marks [itemId] [QueueItemStatus.FAILED] and releases its concurrency slot.
     * A no-op when the item is already terminal (`COMPLETED`, `FAILED`, `DEAD`),
     * per the same guard as [completeItem] (issue #243).
     */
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
     * [retryItem] with [retryDelay] in `kotlin.time.Duration` (design notes, D23): a
     * default-bodied twin that converts and delegates to the `java.time` member above, so
     * an implementor gains it without changing. A non-finite [retryDelay]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public suspend fun retryItem(itemId: QueueItemId, retryDelay: KotlinDuration) {
        retryItem(itemId, retryDelay.toFiniteJavaDuration("retryDelay"))
    }

    /**
     * Parks [itemId] back into [QueueItemStatus.PENDING] because its consumer
     * handler ended in a durable wait (issue #216) — the yield-park twin of
     * [retryItem] with the failure counting removed: the attempt counter is
     * **not** incremented (a durable wait is not a failure; the failure policy
     * counts only real failures), [QueueSpec.maxFailures] is never consulted,
     * and no terminal verdict is involved — no new status exists between
     * PENDING and RUNNING. The concurrency slot is released (a PENDING row is
     * not counted by the claim gate), the lease columns are cleared, and the
     * item becomes claimable again once [retryDelay] has elapsed on the
     * backend's own clock, at the same tail-of-claim-order position [retryItem]
     * uses. Called by [QueuePoller] at its invocation boundary; the parked
     * item's journaled progress replays for free on every re-claim (completed
     * steps skip), and the replay that finally runs past the wait closes item
     * and header together. No-op when the item is not currently
     * [QueueItemStatus.RUNNING].
     */
    public suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration)

    /**
     * [parkItem] with [retryDelay] in `kotlin.time.Duration` (design notes, D23): the
     * same default-bodied twin as the [retryItem] one — converts and delegates to the
     * `java.time` member above; a non-finite [retryDelay] fails fast with
     * [IllegalArgumentException].
     */
    public suspend fun parkItem(itemId: QueueItemId, retryDelay: KotlinDuration) {
        parkItem(itemId, retryDelay.toFiniteJavaDuration("retryDelay"))
    }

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
     * The operator dispatch gate (issue #291): pauses claiming in [queueName] so its
     * pending items stop being claimed while in-flight work drains. The gate lives
     * inside [claimNextItem] — under the backend's per-queue claim serialization (the
     * Postgres advisory lock, the SQLite single-writer transaction) — so [QueuePoller]
     * needs no change: every claim answer after the pause commits is `null`. Semantics:
     *
     * - **Dispatch only**: enqueue stays unbounded — items still persist while paused
     *   (the refusal path stays [enqueue]'s `maxDepth`), and an already-`RUNNING` item
     *   finishes normally: the verdict writes ([completeItem], [failItem],
     *   [retryItem], [parkItem]) are never gated, so the in-flight drain is ordinary.
     * - Parked items (a `yieldRetryDelay` re-claim cadence) wait unclaimed while
     *   paused — the pause outlasts their cadence.
     * - The flag is persisted per queue (the SQL backends' `suspendo_queue_controls`
     *   table — deliberately not the item table, so it outlives item churn and exists
     *   for empty queues), survives restarts, and is read back by [isQueuePaused].
     *
     * Returns `true` once the queue is paused (idempotent on an already-paused
     * queue), `false` when [queueName] is unknown to this journal — the journal holds
     * no persisted trace of it: no item row in any status and no control row (the
     * admin route's registered-[QueueSpec] check answers the host-level unknowns
     * before this call).
     */
    public suspend fun pauseQueue(queueName: String): Boolean

    /**
     * Clears [queueName]'s pause flag (issue #291) so [claimNextItem] claims again —
     * the dispatch gate's release. Claiming keeps the unchanged FIFO claim order: no
     * queue position, lease, or attempt budget is touched by either edge of the gate.
     * Returns `true` once the flag is cleared (idempotent on a not-paused queue),
     * `false` when [queueName] is unknown to this journal, by the same rule as
     * [pauseQueue].
     */
    public suspend fun resumeQueue(queueName: String): Boolean

    /**
     * Returns the persisted pause flag of [queueName] (issue #291): `true` only when
     * [pauseQueue] paused it and [resumeQueue] has not cleared it since; `false` for
     * unknown and never-paused queues. The read half of the gate — the admin queue
     * listing renders it as each summary's `paused` field.
     */
    public suspend fun isQueuePaused(queueName: String): Boolean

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

    /**
     * Writes the run-header verdict COMPLETED for [workflowId] (issue #60
     * semantics) — the host-side half of the queue terminal contract (issue
     * #216). [QueuePoller] calls it at its invocation boundary, **after** the
     * item verdict, outside any journaled access: a successful handler ends
     * with its item and its run header terminal together, so the finished run
     * is retention-prunable (D20). The write is an unconditional upsert — an
     * unknown workflow id **creates** its header, the documented #60
     * finalization semantics, which is what closes the retention hole for
     * queue runs whose handler used no steps (they otherwise finish with no
     * header at all). Unconditional is safe at the boundary: a handler that
     * used steps leaves the header RUNNING (prune-excluded — a prune can never
     * remove it between the last guarded write and this verdict), and the one
     * invocation that can observe an emptied journal (a prune committing under
     * its parked replay) aborts before any write with
     * [WorkflowHistoryPrunedException] — the terminal header this write then
     * lays over the empty history is a harmless tombstone the next prune
     * removes. Idempotent.
     */
    public suspend fun markWorkflowCompleted(workflowId: WorkflowId)

    /**
     * Writes the run-header verdict FAILED for [workflowId] (issue #60
     * semantics) — the failure branch of the queue terminal contract (issue
     * #216): [QueuePoller] calls it at its invocation boundary on every
     * failure-policy outcome (terminal FAILED, capped retry back to PENDING,
     * or dead-letter), after the item verdict, outside any journaled access —
     * so even a capped-retry item, whose run will resume, carries an accurate
     * FAILED header while parked between attempts (the resumed run's first
     * re-executed step re-opens it RUNNING). Never called on a yield — a
     * parked run is not terminal. The write is an unconditional upsert with
     * the same boundary-safety argument as [markWorkflowCompleted].
     * Idempotent.
     */
    public suspend fun markWorkflowFailed(workflowId: WorkflowId)

    /** Returns the number of [QueueItemStatus.PENDING] items currently waiting in [queueName]. */
    public suspend fun queueDepth(queueName: String): Long
}
