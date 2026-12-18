package dev.suspendo.postgres

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.OffsetDateTime

/** Name of the queue-items table created by [QUEUES_DDL_RESOURCE] (D18). */
internal const val QUEUE_ITEMS_TABLE_NAME: String = "suspendo_queue_items"

private val INSERT_QUEUE_ITEM = """
    WITH next_id AS (SELECT nextval(pg_get_serial_sequence('$QUEUE_ITEMS_TABLE_NAME', 'item_id')) AS id)
    INSERT INTO $QUEUE_ITEMS_TABLE_NAME
        (item_id, queue_name, deduplication_key, workflow_id, payload, status, priority, enqueued_at, updated_at)
    SELECT id, ?, ?, 'queue:' || ? || ':' || id, CAST(? AS jsonb), '${QueueItemStatus.PENDING.name}', ?, now(), now()
    FROM next_id
    ON CONFLICT (queue_name, deduplication_key) WHERE deduplication_key IS NOT NULL
    DO NOTHING
    RETURNING item_id, workflow_id
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_DEDUP = """
    SELECT item_id, workflow_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND deduplication_key = ?
""".trimIndent()

private const val ADVISORY_LOCK_QUEUE = "SELECT pg_advisory_xact_lock(hashtext(?))"

private val COUNT_ACTIVE_RUNNING = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.RUNNING.name}' AND lease_until > now()
""".trimIndent()

/**
 * The expired-lease adoption half of the claim. The `NOT EXISTS` anti-join
 * (issue #242 — the queue analogue of the stepped claim's #60/#176 guard)
 * excludes every candidate whose run-header is terminal — COMPLETED or FAILED
 * (one PK probe per candidate, so the scan stays on the
 * `suspendo_queue_items_running` index): a killed queue run's item stays
 * RUNNING with an expiring lease, and without the guard a fresh invocation
 * would adopt it, re-execute the handler, and undo the kill at the invocation
 * boundary. Only `AdminWriteOps.retry` reopens the header and with it the
 * item. Rows without a header are headerless and stay claimable (pre-#60
 * first-run semantics, unchanged).
 */
internal val SELECT_EXPIRED_RUNNING = """
    SELECT q.item_id
    FROM $QUEUE_ITEMS_TABLE_NAME q
    WHERE q.queue_name = ?
      AND q.status = '${QueueItemStatus.RUNNING.name}'
      AND (q.lease_until IS NULL OR q.lease_until <= now())
      AND NOT EXISTS (
          SELECT 1 FROM $WORKFLOW_TABLE_NAME w
          WHERE w.workflow_id = q.workflow_id
            AND w.status IN ('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')
      )
    ORDER BY q.item_id ASC
    FOR UPDATE SKIP LOCKED
    LIMIT 1
""".trimIndent()

/**
 * The next-pending half of the claim — deliberately WITHOUT the terminal-header
 * anti-join (issue #242): a PENDING item under a FAILED header is a legitimate
 * claimable state. The #216 boundary writes the header FAILED on every
 * failure-policy branch (including the capped branch that requeues the item
 * PENDING), and the #122 requeue resumes a terminal-header run without
 * touching the header. A killed run's item is RUNNING and can never reach
 * PENDING on its own, so the [SELECT_EXPIRED_RUNNING] guard is what keeps it
 * unclaimable.
 */
internal val SELECT_NEXT_PENDING = """
    SELECT item_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.PENDING.name}'
      AND (lease_until IS NULL OR lease_until <= now())
    ORDER BY priority DESC,
             updated_at ASC,
             CASE WHEN attempts > 0 THEN 1 ELSE 0 END ASC,
             item_id ASC
    FOR UPDATE SKIP LOCKED
    LIMIT 1
""".trimIndent()

private val LEASE_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.RUNNING.name}',
        leased_by = ?,
        lease_until = now() + (? * interval '1 millisecond'),
        claimed_at = now(),
        updated_at = now()
    WHERE item_id = ?
    RETURNING item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
""".trimIndent()

private val FINISH_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = ?, leased_by = NULL, lease_until = NULL, updated_at = now()
    WHERE item_id = ? AND status IN ('PENDING', 'RUNNING')
""".trimIndent()

private val RETRY_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
        attempts = attempts + 1,
        leased_by = NULL,
        lease_until = now() + (? * interval '1 millisecond'),
        updated_at = now()
    WHERE item_id = ? AND status = '${QueueItemStatus.RUNNING.name}'
""".trimIndent()

/**
 * The yield-park twin of [RETRY_QUEUE_ITEM] (issue #216): identical mechanics
 * minus the attempt increment — a durable wait is not a failure, so the
 * failure counter must not advance while the item parks.
 */
private val PARK_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
        leased_by = NULL,
        lease_until = now() + (? * interval '1 millisecond'),
        updated_at = now()
    WHERE item_id = ? AND status = '${QueueItemStatus.RUNNING.name}'
""".trimIndent()

private val DEAD_LETTER_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.DEAD.name}', leased_by = NULL, lease_until = NULL, updated_at = now()
    WHERE item_id = ? AND status IN ('PENDING', 'RUNNING')
""".trimIndent()

/**
 * The kill path's dead-letter (issue #245): [DEAD_LETTER_QUEUE_ITEM]'s verdict
 * narrowed to the currently-PENDING item — the parked item a kill derives from
 * the workflow id (the #216 derivation) — so a killed run's parked item can
 * never re-claim through the unguarded next-pending arm. A RUNNING item stays
 * untouched: the terminal-header anti-join already fences its expired-lease
 * adoption (issue #242), and a live worker's invocation keeps its verdicts.
 */
private val KILL_DEAD_LETTER_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.DEAD.name}', leased_by = NULL, lease_until = NULL, updated_at = now()
    WHERE item_id = ? AND status = '${QueueItemStatus.PENDING.name}'
""".trimIndent()

private val LIST_QUEUE_ITEMS = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
    ORDER BY item_id ASC
""".trimIndent()

private val LIST_QUEUE_ITEMS_LIMITED = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
    ORDER BY item_id ASC
    LIMIT ?
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_ID = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE item_id = ?
""".trimIndent()

private val LIST_QUEUE_ITEMS_BY_STATUS = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = ?
    ORDER BY item_id ASC
""".trimIndent()

private val LIST_QUEUE_ITEMS_BY_STATUS_LIMITED = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = ?
    ORDER BY item_id ASC
    LIMIT ?
""".trimIndent()

private val COUNT_PENDING_DEPTH = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.PENDING.name}'
""".trimIndent()

private val COUNT_RECENT_LAUNCHES = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND claimed_at > now() - interval '1 second'
""".trimIndent()

private val REQUEUE_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
        attempts = 0,
        leased_by = NULL,
        lease_until = NULL,
        updated_at = now()
    WHERE item_id = ? AND status IN ('${QueueItemStatus.FAILED.name}', '${QueueItemStatus.DEAD.name}')
    RETURNING item_id
""".trimIndent()

private val SELECT_QUEUE_ITEM_STATUS = """
    SELECT status
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE item_id = ?
""".trimIndent()

private val COUNT_QUEUE_ITEMS_BY_STATUS = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = ?
""".trimIndent()

/** The pause controls table created by [QUEUE_PAUSE_DDL_RESOURCE] (issue #291). */
internal const val QUEUE_CONTROLS_TABLE_NAME: String = "suspendo_queue_controls"

/**
 * The persisted pause flag (issue #291): one row per paused (or once-paused)
 * queue. `no rows` — absent row — reads as not paused, so pre-V13 databases and
 * never-paused queues need no row.
 */
private val SELECT_QUEUE_PAUSED = """
    SELECT paused
    FROM $QUEUE_CONTROLS_TABLE_NAME
    WHERE queue_name = ?
""".trimIndent()

/** The pause write (issue #291): an insert for the first write, an update after it. */
private val UPSERT_QUEUE_PAUSED = """
    INSERT INTO $QUEUE_CONTROLS_TABLE_NAME (queue_name, paused)
    VALUES (?, ?)
    ON CONFLICT (queue_name) DO UPDATE SET paused = EXCLUDED.paused
""".trimIndent()

/**
 * The queue-known probe (issue #291): any item row in any status — completed,
 * failed, dead rows keep the queue known — or any control row a previous
 * pause/resume write created (which outlives item churn). A `LIMIT 1` scan:
 * pause/resume are rare operator actions.
 */
private val SELECT_QUEUE_KNOWN = """
    SELECT 1
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
    LIMIT 1
""".trimIndent()

private val SELECT_QUEUE_CONTROL_KNOWN = """
    SELECT 1
    FROM $QUEUE_CONTROLS_TABLE_NAME
    WHERE queue_name = ?
    LIMIT 1
""".trimIndent()

/** Transactional SQL operations backing [PostgresJournal]'s [dev.suspendo.core.QueueJournal] capability (D18). */
// TooManyFunctions: the store mirrors the QueueJournal surface plus the issue-#106
// failure-policy operations — one helper per SQL statement, by convention.
@Suppress("TooManyFunctions")
internal object PostgresQueueStore {

    // LongParameterList: internal store helper matching QueueJournal.enqueue.
    @Suppress("LongParameterList")
    fun enqueue(
        connection: Connection,
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult {
        // Bounded-depth gate (D22, issue #167): the per-queue advisory lock serializes
        // racing enqueues, so the count-then-insert is atomic — under READ COMMITTED a
        // lock-free conditional INSERT could let two transactions both read the
        // pre-insert count and both insert, overshooting exactly at the boundary. A
        // null cap keeps today's lock-free path byte-identical.
        depthGateResult(connection, queueName, deduplicationKey, maxDepth)?.let { return it }
        connection.prepareStatement(INSERT_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setString(2, deduplicationKey)
            stmt.setString(3, queueName)
            stmt.setString(4, payload)
            stmt.setInt(5, priority)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    return EnqueueResult.Accepted(
                        itemId = QueueItemId(rs.getLong("item_id")),
                        workflowId = WorkflowId(rs.getString("workflow_id")),
                    )
                }
            }
        }
        val key = checkNotNull(deduplicationKey) { "INSERT returned no row without deduplicationKey" }
        return checkNotNull(findByDedup(connection, queueName, key)) {
            "deduplicated queue item for ($queueName, $key) disappeared"
        }
    }

    /**
     * The bounded-depth verdict: `null` proceeds to the insert (no cap, under the cap,
     * or the keyed duplicate that already sits in the queue); a non-null result is
     * either the deduplicated existing item or the typed [EnqueueResult.Refused].
     * Runs inside the per-queue advisory lock, so the count-then-insert is atomic.
     */
    // LongParameterList: internal store helper mirroring the enqueue call's knob set.
    @Suppress("LongParameterList")
    private fun depthGateResult(
        connection: Connection,
        queueName: String,
        deduplicationKey: String?,
        maxDepth: Long?,
    ): EnqueueResult? {
        if (maxDepth == null) return null
        connection.prepareStatement(ADVISORY_LOCK_QUEUE).use { stmt ->
            stmt.setString(1, "suspendo_queue:$queueName")
            stmt.executeQuery().close()
        }
        if (deduplicationKey != null) {
            val duplicate = findByDedup(connection, queueName, deduplicationKey)
            if (duplicate != null) return duplicate
        }
        val currentDepth = queueDepth(connection, queueName)
        return if (currentDepth >= maxDepth) {
            EnqueueResult.Refused(
                queueName = queueName,
                maxDepth = maxDepth,
                currentDepth = currentDepth,
            )
        } else {
            null
        }
    }

    /** The deduplicated existing item, or `null` when no row carries the key. */
    private fun findByDedup(connection: Connection, queueName: String, deduplicationKey: String): EnqueueResult.Duplicate? =
        connection.prepareStatement(SELECT_QUEUE_ITEM_BY_DEDUP).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setString(2, deduplicationKey)
            stmt.executeQuery().use { rs ->
                if (rs.next()) {
                    EnqueueResult.Duplicate(
                        itemId = QueueItemId(rs.getLong("item_id")),
                        workflowId = WorkflowId(rs.getString("workflow_id")),
                    )
                } else {
                    null
                }
            }
        }

    // LongParameterList: internal store helper matching QueueJournal.claimNextItem.
    @Suppress("LongParameterList")
    fun claimNextItem(
        connection: Connection,
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        connection.prepareStatement(ADVISORY_LOCK_QUEUE).use { stmt ->
            stmt.setString(1, "suspendo_queue:$queueName")
            stmt.executeQuery().close()
        }
        // The operator pause gate (issue #291): read inside the same per-queue advisory
        // lock as the whole claim, before the concurrency and rate gates — a paused
        // queue claims nothing (a paused queue's parked items wait unclaimed too),
        // while in-flight RUNNING items keep their leases and their verdict writes.
        // Dispatch rate gate (D22, issue #167): judged on the database clock inside
        // the advisory lock, so the trailing one-second window is exact and global
        // across workers on one journal database.
        val gated = isPaused(connection, queueName) ||
            countActiveRunning(connection, queueName) >= maxConcurrency ||
            (maxLaunchesPerSecond != null && countRecentLaunches(connection, queueName) >= maxLaunchesPerSecond)
        if (gated) return null

        val candidateId = findCandidateId(connection, SELECT_EXPIRED_RUNNING, queueName)
            ?: findCandidateId(connection, SELECT_NEXT_PENDING, queueName)
            ?: return null

        return connection.leaseCandidate(candidateId, workerId, leaseDuration)
    }

    private fun countActiveRunning(connection: Connection, queueName: String): Int =
        connection.prepareStatement(COUNT_ACTIVE_RUNNING).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    /** Launches in the trailing one-second window, judged by the database clock (D22). */
    private fun countRecentLaunches(connection: Connection, queueName: String): Int =
        connection.prepareStatement(COUNT_RECENT_LAUNCHES).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    private fun Connection.leaseCandidate(
        candidateId: Long,
        workerId: String,
        leaseDuration: Duration,
    ): QueueItemRecord? = prepareStatement(LEASE_QUEUE_ITEM).use { stmt ->
        stmt.setString(1, workerId)
        stmt.setLong(2, leaseDuration.toMillis())
        stmt.setLong(3, candidateId)
        stmt.executeQuery().use { rs -> if (rs.next()) rs.toQueueItemRecord() else null }
    }

    /** Writes a consumer verdict; a no-op on an already-terminal item (issue #243 finding 1). */
    fun finishItem(connection: Connection, itemId: QueueItemId, status: QueueItemStatus) {
        connection.prepareStatement(FINISH_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, status.name)
            stmt.setLong(2, itemId.value)
            stmt.executeUpdate()
        }
    }

    /** Returns a RUNNING item to PENDING with attempts+1 and a DB-clock re-claim gate (issue #106). */
    fun retryItem(connection: Connection, itemId: QueueItemId, retryDelay: Duration) {
        connection.prepareStatement(RETRY_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, retryDelay.toMillis())
            stmt.setLong(2, itemId.value)
            stmt.executeUpdate()
        }
    }

    /**
     * Parks a RUNNING item to PENDING with its attempt budget untouched and a
     * DB-clock re-claim gate (issue #216) — [retryItem] minus the increment.
     */
    fun parkItem(connection: Connection, itemId: QueueItemId, retryDelay: Duration) {
        connection.prepareStatement(PARK_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, retryDelay.toMillis())
            stmt.setLong(2, itemId.value)
            stmt.executeUpdate()
        }
    }

    /** Transitions a PENDING or RUNNING item to terminal DEAD (issue #106). */
    fun deadLetterItem(connection: Connection, itemId: QueueItemId) {
        connection.prepareStatement(DEAD_LETTER_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeUpdate()
        }
    }

    /**
     * Dead-letters the item only when it is currently PENDING (issue #245) — the
     * kill transaction's best-effort verdict for the parked item derived from the
     * workflow id. Unknown ids and any non-PENDING status match no row and are
     * the tolerated no-ops; the guarded UPDATE is atomic with the kill's header
     * write in the caller's transaction.
     */
    fun deadLetterPendingItem(connection: Connection, itemId: QueueItemId) {
        connection.prepareStatement(KILL_DEAD_LETTER_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeUpdate()
        }
    }

    /**
     * Returns a terminal FAILED/DEAD item to PENDING with a fresh attempt budget, its
     * lease cleared, and a DB-clock `updated_at` putting it at the FIFO tail (issue #122).
     * When the guarded UPDATE matched no row, the same transaction's read-back decides
     * NOT_FOUND vs NOT_TERMINAL.
     */
    fun requeueItem(connection: Connection, itemId: QueueItemId): RequeueResult {
        connection.prepareStatement(REQUEUE_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) return RequeueResult.REQUEUED
            }
        }
        connection.prepareStatement(SELECT_QUEUE_ITEM_STATUS).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeQuery().use { rs ->
                return if (rs.next()) RequeueResult.NOT_TERMINAL else RequeueResult.NOT_FOUND
            }
        }
    }

    /** Bounded per-status count for gauges and admin listings (issue #122). */
    fun countQueueItems(connection: Connection, queueName: String, status: QueueItemStatus): Long =
        connection.prepareStatement(COUNT_QUEUE_ITEMS_BY_STATUS).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setString(2, status.name)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    /**
     * Pauses claiming in [queueName] (issue #291): `false` when the database holds no
     * trace of the queue — no item row in any status and no control row — `true` once
     * the flag is set (idempotent). The advisory lock serializes this against the
     * claim's own lock acquisition, so a claim either read the flag before this
     * commit or reads it after: no claim slips between the pause and the flag.
     */
    fun pauseQueue(connection: Connection, queueName: String): Boolean =
        withQueueControlLock(connection, queueName) { upsertPaused(connection, queueName, paused = true) }

    /**
     * Clears [queueName]'s pause flag (issue #291): `false` unknown by the same rule
     * as [pauseQueue], `true` once cleared (idempotent on a not-paused queue).
     */
    fun resumeQueue(connection: Connection, queueName: String): Boolean =
        withQueueControlLock(connection, queueName) { upsertPaused(connection, queueName, paused = false) }

    /** The persisted pause flag read (issue #291): an absent row reads as not paused. */
    fun isPaused(connection: Connection, queueName: String): Boolean =
        connection.prepareStatement(SELECT_QUEUE_PAUSED).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> rs.next() && rs.getBoolean("paused") }
        }

    /** Takes the claim path's advisory lock, runs [block], and reports whether the queue is known. */
    private fun withQueueControlLock(connection: Connection, queueName: String, block: () -> Unit): Boolean {
        connection.prepareStatement(ADVISORY_LOCK_QUEUE).use { stmt ->
            stmt.setString(1, "suspendo_queue:$queueName")
            stmt.executeQuery().close()
        }
        val known = queueIsKnown(connection, queueName)
        if (known) block()
        return known
    }

    /** True when the database holds any persisted trace of [queueName] (issue #291). */
    private fun queueIsKnown(connection: Connection, queueName: String): Boolean =
        queueHasItemRow(connection, queueName) || queueHasControlRow(connection, queueName)

    /** True when any item row in any status carries [queueName] (issue #291). */
    private fun queueHasItemRow(connection: Connection, queueName: String): Boolean =
        connection.prepareStatement(SELECT_QUEUE_KNOWN).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> rs.next() }
        }

    /** True when a previous pause/resume write created [queueName]'s control row (issue #291). */
    private fun queueHasControlRow(connection: Connection, queueName: String): Boolean =
        connection.prepareStatement(SELECT_QUEUE_CONTROL_KNOWN).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> rs.next() }
        }

    /** The flag write: one upsert per pause/resume (issue #291). */
    private fun upsertPaused(connection: Connection, queueName: String, paused: Boolean) {
        connection.prepareStatement(UPSERT_QUEUE_PAUSED).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setBoolean(2, paused)
            stmt.executeUpdate()
        }
    }

    /**
     * Lists queue items in `item_id ASC` order with an optional backend-side row cap
     * (issue #136): when [limit] is non-null the SQL gains `LIMIT ?`, so the database —
     * not the caller — bounds the result. A non-positive [limit] fails fast.
     */
    // LongParameterList: internal store helper matching QueueJournal.listQueueItems + the issue-#136 row cap.
    @Suppress("LongParameterList")
    fun listQueueItems(
        connection: Connection,
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> {
        require(limit == null || limit > 0) { "limit must be positive when given, got $limit" }
        val sql = listQueueItemsSql(status, limit)
        return connection.prepareStatement(sql).use { stmt ->
            var index = 1
            stmt.setString(index++, queueName)
            if (status != null) stmt.setString(index++, status.name)
            if (limit != null) stmt.setInt(index, limit)
            stmt.executeQuery().use { rs ->
                buildList {
                    while (rs.next()) add(rs.toQueueItemRecord())
                }
            }
        }
    }

    /** The listing statement for the `(status, limit)` shape: every variant orders by `item_id ASC`. */
    private fun listQueueItemsSql(status: QueueItemStatus?, limit: Int?): String = when (limit) {
        null -> if (status == null) LIST_QUEUE_ITEMS else LIST_QUEUE_ITEMS_BY_STATUS
        else -> if (status == null) LIST_QUEUE_ITEMS_LIMITED else LIST_QUEUE_ITEMS_BY_STATUS_LIMITED
    }

    /** Returns the persisted [QueueItemRecord] for [itemId], or `null` when it does not exist (issue #108). */
    fun getQueueItem(connection: Connection, itemId: QueueItemId): QueueItemRecord? =
        connection.prepareStatement(SELECT_QUEUE_ITEM_BY_ID).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toQueueItemRecord() else null }
        }

    fun queueDepth(connection: Connection, queueName: String): Long =
        connection.prepareStatement(COUNT_PENDING_DEPTH).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    private fun findCandidateId(connection: Connection, sql: String, queueName: String): Long? =
        connection.prepareStatement(sql).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong("item_id") else null }
        }

    private fun ResultSet.toQueueItemRecord(): QueueItemRecord = QueueItemRecord(
        itemId = QueueItemId(getLong("item_id")),
        queueName = getString("queue_name"),
        deduplicationKey = getString("deduplication_key"),
        workflowId = WorkflowId(getString("workflow_id")),
        payload = getString("payload")?.let(::unwrapRawPayload), // callers read the exact string enqueued (issue #191)
        status = QueueItemStatus.valueOf(getString("status")),
        leasedBy = getString("leased_by"),
        leaseUntil = getObject("lease_until", OffsetDateTime::class.java)?.toInstant(),
        enqueuedAt = getObject("enqueued_at", OffsetDateTime::class.java)?.toInstant(),
        attempts = getInt("attempts"),
        priority = getInt("priority"),
        claimedAt = getObject("claimed_at", OffsetDateTime::class.java)?.toInstant(),
    )
}
