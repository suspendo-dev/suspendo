package dev.suspendo.test

import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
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
            item.queueName == queueName && item.status == QueueItemStatus.PENDING
        }
    }

    fun finishItem(itemId: QueueItemId, status: QueueItemStatus) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            items[itemId] = existing.copy(status = status, leasedBy = null, leaseUntil = null)
        }
    }

    fun listQueueItems(queueName: String, status: QueueItemStatus?): List<QueueItemRecord> =
        synchronized(lock) {
            items.values.filter { item ->
                item.queueName == queueName && (status == null || item.status == status)
            }
        }

    fun queueDepth(queueName: String): Long =
        synchronized(lock) {
            items.values.count { item ->
                item.queueName == queueName && item.status == QueueItemStatus.PENDING
            }.toLong()
        }
}
