package dev.suspendo.test

import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueWorkflowId
import java.time.Duration

/** Thread-safe in-memory store backing [InMemoryJournal]'s [dev.suspendo.core.QueueJournal] capability (D18). */
internal class InMemoryQueueStore(private val clock: Clock) {

    private val lock = Any()
    private var nextId = 1L
    private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
    private val dedupIndex = HashMap<Pair<String, String>, QueueItemId>()

    fun enqueue(queueName: String, payload: String?, deduplicationKey: String?): EnqueueResult =
        synchronized(lock) {
            if (deduplicationKey != null) {
                val existingId = dedupIndex[queueName to deduplicationKey]
                if (existingId != null) {
                    val existing = checkNotNull(items[existingId])
                    return EnqueueResult.Duplicate(existing.itemId, existing.workflowId)
                }
            }
            val itemId = QueueItemId(nextId++)
            val workflowId = queueWorkflowId(queueName, itemId)
            val record = QueueItemRecord(
                itemId = itemId,
                queueName = queueName,
                deduplicationKey = deduplicationKey,
                workflowId = workflowId,
                payload = payload,
                status = QueueItemStatus.PENDING,
                enqueuedAt = clock.now(),
            )
            items[itemId] = record
            if (deduplicationKey != null) {
                dedupIndex[queueName to deduplicationKey] = itemId
            }
            EnqueueResult.Accepted(itemId, workflowId)
        }

    // LongParameterList: internal store helper matching QueueJournal.claimNextItem.
    @Suppress("LongParameterList")
    fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
    ): QueueItemRecord? {
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
        require(leaseDuration.toMillis() > 0) { "leaseDuration must be positive, got $leaseDuration" }
        return synchronized(lock) {
            val now = clock.now()
            if (countActiveRunning(queueName, now) >= maxConcurrency) return null

            val candidate = findCandidate(queueName, now) ?: return null
            val claimed = candidate.copy(
                status = QueueItemStatus.RUNNING,
                leasedBy = workerId,
                leaseUntil = now.plus(leaseDuration),
            )
            items[claimed.itemId] = claimed
            claimed
        }
    }

    private fun countActiveRunning(queueName: String, now: java.time.Instant): Int =
        items.values.count { item ->
            item.queueName == queueName &&
                item.status == QueueItemStatus.RUNNING &&
                item.leaseUntil != null &&
                item.leaseUntil!!.isAfter(now)
        }

    private fun findCandidate(queueName: String, now: java.time.Instant): QueueItemRecord? {
        val expired = items.values.firstOrNull { item ->
            item.queueName == queueName &&
                item.status == QueueItemStatus.RUNNING &&
                (item.leaseUntil == null || !item.leaseUntil!!.isAfter(now))
        }
        return expired ?: items.values.firstOrNull { item ->
            item.queueName == queueName &&
                item.status == QueueItemStatus.PENDING &&
                (item.leaseUntil == null || !item.leaseUntil!!.isAfter(now))
        }
    }

    fun finishItem(itemId: QueueItemId, status: QueueItemStatus) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            items[itemId] = existing.copy(status = status, leasedBy = null, leaseUntil = null)
        }
    }

    /**
     * Returns a RUNNING item to PENDING with attempts+1 (issue #106). The item is
     * re-inserted at the back of the store (mirroring the SQL backends' `updated_at`
     * claim order: a retried item never jumps ahead of items enqueued before its
     * failure) and gated on `lease_until = now + retryDelay` so re-claims wait out
     * the backoff on the injected clock.
     */
    fun retryItem(itemId: QueueItemId, retryDelay: Duration) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            if (existing.status != QueueItemStatus.RUNNING) return
            items.remove(itemId)
            items[itemId] = existing.copy(
                status = QueueItemStatus.PENDING,
                leasedBy = null,
                leaseUntil = clock.now().plus(retryDelay),
                attempts = existing.attempts + 1,
            )
        }
    }

    /** Transitions a PENDING or RUNNING item to terminal DEAD (issue #106). */
    fun deadLetterItem(itemId: QueueItemId) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            if (existing.status != QueueItemStatus.PENDING && existing.status != QueueItemStatus.RUNNING) return
            items[itemId] = existing.copy(status = QueueItemStatus.DEAD, leasedBy = null, leaseUntil = null)
        }
    }

    /**
     * Returns a terminal FAILED/DEAD item to PENDING with attempts reset to 0 and its
     * lease cleared (issue #122). The item is re-inserted at the back of the store,
     * mirroring the SQL backends' `updated_at` tail-of-FIFO claim order: a requeued
     * item never jumps ahead of items enqueued while it was dead.
     */
    fun requeueItem(itemId: QueueItemId): RequeueResult =
        synchronized(lock) {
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
            RequeueResult.REQUEUED
        }

    /** Bounded per-status count for gauges and admin listings (issue #122). */
    fun countQueueItems(queueName: String, status: QueueItemStatus): Long =
        synchronized(lock) {
            items.values.count { item ->
                item.queueName == queueName && item.status == status
            }.toLong()
        }

    /**
     * Lists items in insertion ([QueueItemId]) order with an optional row cap (issue #136):
     * a non-null [limit] stops the scan at the first `limit` matches, so the unbounded
     * match list is never materialized just to trim it. A non-positive [limit] fails fast.
     */
    fun listQueueItems(queueName: String, status: QueueItemStatus?, limit: Int?): List<QueueItemRecord> =
        synchronized(lock) {
            require(limit == null || limit > 0) { "limit must be positive when given, got $limit" }
            val matched = ArrayList<QueueItemRecord>()
            for (item in items.values) {
                if (item.queueName == queueName && (status == null || item.status == status)) {
                    matched.add(item)
                    if (matched.size == limit) break
                }
            }
            matched
        }

    /** Returns the persisted record for [itemId], or `null` when it does not exist (issue #108). */
    fun getItem(itemId: QueueItemId): QueueItemRecord? = synchronized(lock) { items[itemId] }

    fun queueDepth(queueName: String): Long =
        synchronized(lock) {
            items.values.count { item ->
                item.queueName == queueName && item.status == QueueItemStatus.PENDING
            }.toLong()
        }

    /**
     * D20 retention: deletes every queue item whose consumer run [workflowId] was
     * pruned — in any status, terminal or not — releasing its `(queueName,
     * deduplicationKey)` so a later enqueue with the same key is accepted again.
     * Returns the number of item rows actually removed.
     */
    fun pruneWorkflow(workflowId: WorkflowId): Int = synchronized(lock) {
        val removed = items.values.filter { it.workflowId == workflowId }
        for (record in removed) {
            items.remove(record.itemId)
            val key = record.deduplicationKey
            if (key != null && dedupIndex[record.queueName to key] == record.itemId) {
                dedupIndex.remove(record.queueName to key)
            }
        }
        removed.size
    }
}
