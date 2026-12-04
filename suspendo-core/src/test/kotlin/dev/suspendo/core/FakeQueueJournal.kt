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
    private var nextId = 1L
    private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
    private val dedup = mutableMapOf<Pair<String, String>, QueueItemId>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = steps[ref]

    // No run headers exist in this fake: the guarded replay start's touch answers
    // "no header" — the safe first-run verdict (design notes, D20; issue #140).
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): Boolean = false
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        steps.putIfAbsent(ref, outcome)
    }
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        steps[ref] = outcome
    }

    override suspend fun enqueue(queueName: String, payload: String?, deduplicationKey: String?): EnqueueResult {
        if (deduplicationKey != null) {
            dedup[queueName to deduplicationKey]?.let { id ->
                val existing = checkNotNull(items[id])
                return EnqueueResult.Duplicate(existing.itemId, existing.workflowId)
            }
        }
        val id = QueueItemId(nextId++)
        val wf = queueWorkflowId(queueName, id)
        items[id] = QueueItemRecord(id, queueName, deduplicationKey, wf, payload, QueueItemStatus.PENDING)
        if (deduplicationKey != null) dedup[queueName to deduplicationKey] = id
        return EnqueueResult.Accepted(id, wf)
    }

    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
    ): QueueItemRecord? {
        val active = items.values.count { it.queueName == queueName && it.status == QueueItemStatus.RUNNING }
        if (active >= maxConcurrency) return null
        val next = items.values.firstOrNull { it.queueName == queueName && it.status == QueueItemStatus.PENDING } ?: return null
        val claimed = next.copy(status = QueueItemStatus.RUNNING, leasedBy = workerId, leaseUntil = Instant.now().plus(leaseDuration))
        items[claimed.itemId] = claimed
        return claimed
    }

    override suspend fun completeItem(itemId: QueueItemId) {
        items[itemId]?.let { items[itemId] = it.copy(status = QueueItemStatus.COMPLETED, leasedBy = null, leaseUntil = null) }
    }

    override suspend fun failItem(itemId: QueueItemId) {
        items[itemId]?.let { items[itemId] = it.copy(status = QueueItemStatus.FAILED, leasedBy = null, leaseUntil = null) }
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
            leaseUntil = null,
            attempts = existing.attempts + 1,
        )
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
