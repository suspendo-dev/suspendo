package dev.suspendo.test

import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueWorkflowId
import java.time.Duration

/**
 * Thread-safe in-memory store backing [InMemoryJournal]'s [dev.suspendo.core.QueueJournal]
 * capability (D18). [headerStatus] reads the owning journal's run-header verdict for the
 * claim's terminal-header anti-join (issue #242) — a plain map read, deliberately taken
 * without the journal's header lock: the claim holds this store's lock, and the journal's
 * prune path takes the two locks in the opposite order.
 */
internal class InMemoryQueueStore(
    private val clock: Clock,
    private val headerStatus: (WorkflowId) -> StepStatus?,
) {

    private val lock = Any()
    private var nextId = 1L
    private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
    private val dedupIndex = HashMap<Pair<String, String>, QueueItemId>()

    /**
     * The persisted pause flags (issue #291) — the in-memory twin of the SQL backends'
     * `suspendo_queue_controls` rows: an entry exists only once a pause/resume write
     * created it (a queue the journal never wrote stays unknown), and the entry — not
     * the item rows — carries the state, so it outlives item churn.
     */
    private val queueControls = HashMap<String, Boolean>()

    // LongParameterList: internal store helper matching QueueJournal.enqueue.
    @Suppress("LongParameterList")
    fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult =
        synchronized(lock) {
            if (deduplicationKey != null) {
                val existingId = dedupIndex[queueName to deduplicationKey]
                if (existingId != null) {
                    val existing = checkNotNull(items[existingId])
                    return EnqueueResult.Duplicate(existing.itemId, existing.workflowId)
                }
            }
            // Bounded-depth gate (D22, issue #167): the same lock guards the
            // count-then-insert, so the boundary is exact under concurrency.
            if (maxDepth != null) {
                val currentDepth = pendingDepth(queueName)
                if (currentDepth >= maxDepth) {
                    return EnqueueResult.Refused(
                        queueName = queueName,
                        maxDepth = maxDepth,
                        currentDepth = currentDepth,
                    )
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
                priority = priority,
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
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
        require(leaseDuration.toMillis() > 0) { "leaseDuration must be positive, got $leaseDuration" }
        return synchronized(lock) {
            val now = clock.now()
            // The operator pause gate (issue #291): judged inside the same lock as the
            // claim, before the concurrency and rate gates — a paused queue claims
            // nothing, while in-flight RUNNING items keep their leases and verdicts.
            // Dispatch rate gate (D22, issue #167): the trailing one-second launch
            // window on the injected clock, inside the same lock as the claim.
            val gated = queueControls[queueName] == true ||
                countActiveRunning(queueName, now) >= maxConcurrency ||
                (maxLaunchesPerSecond != null && recentLaunchCount(queueName, now) >= maxLaunchesPerSecond)
            if (gated) return null
            val candidate = findCandidate(queueName, now) ?: return null
            val claimed = candidate.copy(
                status = QueueItemStatus.RUNNING,
                leasedBy = workerId,
                leaseUntil = now.plus(leaseDuration),
                claimedAt = now,
            )
            items[claimed.itemId] = claimed
            claimed
        }
    }

    /** Launches in the trailing one-second window, judged on the injected clock (D22). */
    private fun recentLaunchCount(queueName: String, now: java.time.Instant): Int =
        items.values.count { item ->
            item.queueName == queueName && item.claimedAt?.isAfter(now.minusMillis(1_000L)) == true
        }

    private fun countActiveRunning(queueName: String, now: java.time.Instant): Int =
        items.values.count { item ->
            item.queueName == queueName &&
                item.status == QueueItemStatus.RUNNING &&
                item.leaseUntil != null &&
                item.leaseUntil!!.isAfter(now)
        }

    private fun pendingDepth(queueName: String): Long =
        items.values.count { item -> item.queueName == queueName && item.status == QueueItemStatus.PENDING }.toLong()

    /**
     * Expired-lease adoption first in insertion order (unchanged), then the next
     * `PENDING` item by the D22 claim order. The LinkedHashMap insertion order is the
     * `(updated_at ASC, fresh-before-retried, item_id ASC)` order — retries and
     * requeues move their item to the back — so selecting the maximum [priority]
     * with first-occurrence tie-breaking (`maxWithOrNull` keeps the earliest of
     * equals) yields the full `priority DESC, updated_at ASC, fresh-before-retried,
     * item_id ASC` order, degenerating to the exact pre-D22 FIFO order for all-zero
     * priorities. The expired-RUNNING branch skips candidates whose run-header is
     * terminal (issue #242 — the in-memory twin of the SQL anti-join): a killed
     * run's item stays unclaimable forever; headerless rows stay claimable
     * (pre-#60 semantics). The PENDING branch is deliberately unguarded — a
     * PENDING item under a FAILED header is the failure policy's capped-retry
     * state and the operator requeue's state, both legitimate claims.
     */
    private fun findCandidate(queueName: String, now: java.time.Instant): QueueItemRecord? {
        val expired = items.values.firstOrNull { item ->
            item.queueName == queueName &&
                item.status == QueueItemStatus.RUNNING &&
                (item.leaseUntil == null || !item.leaseUntil!!.isAfter(now)) &&
                !headerIsTerminal(item.workflowId)
        }
        if (expired != null) return expired
        return items.values
            .filter { item ->
                item.queueName == queueName &&
                    item.status == QueueItemStatus.PENDING &&
                    (item.leaseUntil == null || !item.leaseUntil!!.isAfter(now))
            }
            .maxWithOrNull(compareBy { it.priority })
    }

    /** True when [workflowId]'s run-header verdict is terminal — the #242 claim guard. */
    private fun headerIsTerminal(workflowId: WorkflowId): Boolean =
        headerStatus(workflowId).let { it == StepStatus.COMPLETED || it == StepStatus.FAILED }

    fun finishItem(itemId: QueueItemId, status: QueueItemStatus) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            if (existing.status != QueueItemStatus.PENDING && existing.status != QueueItemStatus.RUNNING) return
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

    /**
     * Parks a RUNNING item to PENDING with its attempt budget untouched (issue
     * #216) — [retryItem] minus the increment: a durable wait is not a
     * failure. Same clock-gated re-claim and back-of-store (tail-of-FIFO)
     * mechanics.
     */
    fun parkItem(itemId: QueueItemId, retryDelay: Duration) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            if (existing.status != QueueItemStatus.RUNNING) return
            items.remove(itemId)
            items[itemId] = existing.copy(
                status = QueueItemStatus.PENDING,
                leasedBy = null,
                leaseUntil = clock.now().plus(retryDelay),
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
     * Dead-letters the item only when it is currently PENDING (issue #245) — the
     * kill seam's best-effort verdict for the parked item derived from the
     * workflow id (the #216 derivation): a parked item left PENDING under a
     * terminal header would re-claim through the unguarded next-pending arm.
     * Unknown ids and any non-PENDING status are the tolerated no-ops.
     */
    fun deadLetterPendingItem(itemId: QueueItemId) {
        synchronized(lock) {
            val existing = items[itemId] ?: return
            if (existing.status != QueueItemStatus.PENDING) return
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
     * Pauses claiming in [queueName] (issue #291): `false` when the store holds no
     * trace of the queue — no item row in any status and no control entry — `true`
     * once the flag is set (idempotent). Enqueue is untouched: the depth gate keeps
     * its own path, so items still persist while paused.
     */
    fun pauseQueue(queueName: String): Boolean = synchronized(lock) {
        if (!queueIsKnown(queueName)) return false
        queueControls[queueName] = true
        true
    }

    /**
     * Clears [queueName]'s pause flag (issue #291): `false` unknown by the same rule
     * as [pauseQueue], `true` once cleared (idempotent on a not-paused queue).
     */
    fun resumeQueue(queueName: String): Boolean = synchronized(lock) {
        if (!queueIsKnown(queueName)) return false
        queueControls[queueName] = false
        true
    }

    /** The persisted pause flag read (issue #291): `false` for unknown and never-paused queues. */
    fun isQueuePaused(queueName: String): Boolean = synchronized(lock) {
        queueControls[queueName] == true
    }

    /**
     * True when the store holds any persisted trace of [queueName] — an item row in
     * any status, or a control entry a previous pause/resume write created (which
     * outlives item churn, mirroring the SQL controls table).
     */
    private fun queueIsKnown(queueName: String): Boolean =
        queueControls.containsKey(queueName) || items.values.any { it.queueName == queueName }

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
