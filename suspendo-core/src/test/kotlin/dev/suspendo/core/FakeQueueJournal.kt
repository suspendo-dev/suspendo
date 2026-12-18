package dev.suspendo.core

import java.time.Duration
import java.time.Instant

/**
 * Minimal in-memory [Journal] + [QueueJournal] shared by the core queue specs
 * (QueuePollerSpec, SuspendoEnqueueAndAwaitSpec): enough protocol to drive the
 * real engine deterministically without a database.
 */
internal open class FakeQueueJournal : Journal, QueueJournal {
    val steps = mutableMapOf<StepRef, StepOutcome>()

    /**
     * The run-header rows the fake carries (issue #216): the first
     * [markRunning] creates/reopens it RUNNING and the boundary verdicts
     * finalize it — the same lifecycle the SQL backends keep in
     * `suspendo_workflows`. Spec-visible so the lifecycle matrix can assert
     * header states.
     */
    val headers = mutableMapOf<WorkflowId, StepStatus>()
    private var nextId = 1L
    private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
    private val dedup = mutableMapOf<Pair<String, String>, QueueItemId>()
    private val timers = mutableMapOf<TimerRef, TimerRecord>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = steps[ref]

    // The guarded replay start (D20, issue #140): the fake answers with real
    // header existence — a stepped run leaves a RUNNING header, so re-runs
    // observe it, and a headerless first run pays the sticky negative verdict.
    // Engine-written headers carry fence 0 (issue #223): the fake writes no
    // admin verdicts.
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? =
        if (headers.containsKey(workflowId)) WorkflowHeaderTouch(0) else null

    override suspend fun markRunning(ref: StepRef) {
        headers[ref.workflowId] = StepStatus.RUNNING
    }
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        steps.putIfAbsent(ref, outcome)
    }
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        steps[ref] = outcome
    }

    // The durable-sleep half (D4): enough of the timer protocol for the queue
    // lifecycle specs to yield a handler on a journaled timer.
    override suspend fun lookupTimer(ref: TimerRef): TimerRecord? = timers[ref]
    override suspend fun scheduleTimer(record: TimerRecord) {
        timers[record.ref] = record
    }
    override suspend fun pollDueTimers(now: Instant): List<TimerRecord> =
        timers.values.filter { it.status == TimerStatus.SCHEDULED && !now.isBefore(it.dueAt) }
    override suspend fun markTimerFired(ref: TimerRef) {
        timers.compute(ref) { _, existing -> existing?.copy(status = TimerStatus.FIRED) }
    }

    override suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult {
        if (deduplicationKey != null) {
            dedup[queueName to deduplicationKey]?.let { id ->
                val existing = checkNotNull(items[id])
                return EnqueueResult.Duplicate(existing.itemId, existing.workflowId)
            }
        }
        if (maxDepth != null) {
            val depth = items.values.count { it.queueName == queueName && it.status == QueueItemStatus.PENDING }.toLong()
            if (depth >= maxDepth) return EnqueueResult.Refused(queueName, maxDepth, depth)
        }
        val id = QueueItemId(nextId++)
        val wf = queueWorkflowId(queueName, id)
        items[id] = QueueItemRecord(id, queueName, deduplicationKey, wf, payload, QueueItemStatus.PENDING, priority = priority)
        if (deduplicationKey != null) dedup[queueName to deduplicationKey] = id
        return EnqueueResult.Accepted(id, wf)
    }

    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        val now = Instant.now()
        // The pause gate (issue #291): a paused queue claims nothing.
        if (pausedQueues[queueName] == true) return null
        val gated = countActiveRunning(queueName) >= maxConcurrency || rateGateFull(queueName, now, maxLaunchesPerSecond)
        val next = if (gated) {
            null
        } else {
            items.values
                .filter { item ->
                    item.queueName == queueName &&
                        item.status == QueueItemStatus.PENDING &&
                        (item.leaseUntil == null || !item.leaseUntil.isAfter(now))
                }
                .maxWithOrNull(compareBy { it.priority })
        } ?: return null
        val claimed = next.copy(
            status = QueueItemStatus.RUNNING,
            leasedBy = workerId,
            leaseUntil = now.plus(leaseDuration),
            claimedAt = now,
        )
        items[claimed.itemId] = claimed
        return claimed
    }

    // The pause gate (issue #291): same shape as the real backends — judged inside the
    // claim, `false` for a queue the fake holds no trace of.
    private val pausedQueues = mutableMapOf<String, Boolean>()

    override suspend fun pauseQueue(queueName: String): Boolean {
        if (!pausedQueues.containsKey(queueName) && items.values.none { it.queueName == queueName }) return false
        pausedQueues[queueName] = true
        return true
    }

    override suspend fun resumeQueue(queueName: String): Boolean {
        if (!pausedQueues.containsKey(queueName) && items.values.none { it.queueName == queueName }) return false
        pausedQueues[queueName] = false
        return true
    }

    override suspend fun isQueuePaused(queueName: String): Boolean = pausedQueues[queueName] == true

    private fun countActiveRunning(queueName: String): Int =
        items.values.count { it.queueName == queueName && it.status == QueueItemStatus.RUNNING }

    /** True when the trailing one-second launch window has reached the cap (D22). */
    private fun rateGateFull(queueName: String, now: Instant, maxLaunchesPerSecond: Int?): Boolean =
        maxLaunchesPerSecond != null && items.values.count { item ->
            item.queueName == queueName && item.claimedAt?.isAfter(now.minusMillis(1_000L)) == true
        } >= maxLaunchesPerSecond

    // Terminal-guarded like the real backends (issue #243): a stale verdict never
    // moves an already-terminal item.
    override suspend fun completeItem(itemId: QueueItemId) {
        items[itemId]?.let {
            if (it.status == QueueItemStatus.PENDING || it.status == QueueItemStatus.RUNNING) {
                items[itemId] = it.copy(status = QueueItemStatus.COMPLETED, leasedBy = null, leaseUntil = null)
            }
        }
    }

    override suspend fun failItem(itemId: QueueItemId) {
        items[itemId]?.let {
            if (it.status == QueueItemStatus.PENDING || it.status == QueueItemStatus.RUNNING) {
                items[itemId] = it.copy(status = QueueItemStatus.FAILED, leasedBy = null, leaseUntil = null)
            }
        }
    }

    // Mirrors the real backends: the retried item re-enters PENDING at the BACK of the
    // claim order (updated_at semantics) so it never jumps ahead of older pending items.
    override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) {
        val existing = items[itemId] ?: return
        if (existing.status != QueueItemStatus.RUNNING) return
        items.remove(itemId)
        items[itemId] = existing.copy(
            status = QueueItemStatus.PENDING,
            leasedBy = null,
            leaseUntil = Instant.now().plus(retryDelay),
            attempts = existing.attempts + 1,
        )
    }

    // The yield-park twin (issue #216): same mechanics minus the attempt increment.
    override suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration) {
        val existing = items[itemId] ?: return
        if (existing.status != QueueItemStatus.RUNNING) return
        items.remove(itemId)
        items[itemId] = existing.copy(
            status = QueueItemStatus.PENDING,
            leasedBy = null,
            leaseUntil = Instant.now().plus(retryDelay),
        )
    }

    // The boundary verdict writes (issue #216): unconditional upserts — an
    // unknown workflow id creates its header, the documented #60 semantics.
    override suspend fun markWorkflowCompleted(workflowId: WorkflowId) {
        headers[workflowId] = StepStatus.COMPLETED
    }
    override suspend fun markWorkflowFailed(workflowId: WorkflowId) {
        headers[workflowId] = StepStatus.FAILED
    }

    override suspend fun deadLetterItem(itemId: QueueItemId) {
        items[itemId]?.let { existing ->
            if (existing.status != QueueItemStatus.PENDING && existing.status != QueueItemStatus.RUNNING) return
            items[itemId] = existing.copy(status = QueueItemStatus.DEAD, leasedBy = null, leaseUntil = null)
        }
    }

    // Mirrors the real backends: terminal FAILED/DEAD only, attempts reset to 0, lease
    // cleared, and the item re-enters PENDING at the BACK of the claim order (updated_at
    // tail-of-FIFO semantics).
    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult {
        val existing = items[itemId] ?: return RequeueResult.NOT_FOUND
        if (existing.status != QueueItemStatus.FAILED && existing.status != QueueItemStatus.DEAD) {
            return RequeueResult.NOT_TERMINAL
        }
        items.remove(itemId)
        items[itemId] = existing.copy(
            status = QueueItemStatus.PENDING,
            leasedBy = null,
            leaseUntil = null,
            attempts = 0,
        )
        return RequeueResult.REQUEUED
    }

    override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long =
        items.values.count { it.queueName == queueName && it.status == status }.toLong()

    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = items[itemId]

    override suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> {
        require(limit == null || limit > 0) { "limit must be positive when given, got $limit" }
        return items.values
            .filter { it.queueName == queueName && (status == null || it.status == status) }
            .let { records -> if (limit == null) records else records.take(limit) }
    }

    override suspend fun queueDepth(queueName: String): Long =
        items.values.count { it.queueName == queueName && it.status == QueueItemStatus.PENDING }.toLong()
}
