package dev.suspendo.sqlite

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueWorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant

internal const val QUEUE_ITEMS_TABLE_NAME: String = "suspendo_queue_items"

/** The `attempts` column added by the failure policy (issue #106); its absence marks a pre-0.5 table. */
internal const val QUEUE_ATTEMPTS_COLUMN: String = "attempts"

/**
 * The final-shape queue-items table DDL, used by the in-place rebuild that upgrades
 * pre-failure-policy databases (issue #106): SQLite cannot ALTER a table to add a
 * `NOT NULL` column and a widened status CHECK in one step, so the old table is renamed,
 * rebuilt at the final shape, copied (attempts = 0), and dropped.
 */
internal val QUEUE_ITEMS_FAILURE_POLICY_DDL = """
    CREATE TABLE $QUEUE_ITEMS_TABLE_NAME (
        item_id           INTEGER PRIMARY KEY AUTOINCREMENT,
        queue_name        TEXT    NOT NULL,
        deduplication_key TEXT    NULL,
        workflow_id       TEXT    NOT NULL UNIQUE,
        payload           TEXT    NULL,
        status            TEXT    NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD')),
        leased_by         TEXT    NULL,
        lease_until       INTEGER NULL,
        enqueued_at       INTEGER NOT NULL,
        updated_at        INTEGER NOT NULL,
        $QUEUE_ATTEMPTS_COLUMN          INTEGER NOT NULL DEFAULT 0
    )
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_DEDUP = """
    SELECT item_id, workflow_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND deduplication_key = ?
""".trimIndent()

private val INSERT_QUEUE_ITEM = """
    INSERT INTO $QUEUE_ITEMS_TABLE_NAME
        (queue_name, deduplication_key, workflow_id, payload, status, enqueued_at, updated_at)
    VALUES (?, ?, '', ?, '${QueueItemStatus.PENDING.name}', ?, ?)
""".trimIndent()

private val UPDATE_QUEUE_WORKFLOW_ID = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME SET workflow_id = ? WHERE item_id = ?
""".trimIndent()

private val COUNT_ACTIVE_RUNNING = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.RUNNING.name}' AND lease_until > ?
""".trimIndent()

private val SELECT_EXPIRED_RUNNING = """
    SELECT item_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
      AND status = '${QueueItemStatus.RUNNING.name}'
      AND (lease_until IS NULL OR lease_until <= ?)
    ORDER BY item_id ASC
    LIMIT 1
""".trimIndent()

private val SELECT_NEXT_PENDING = """
    SELECT item_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.PENDING.name}'
      AND (lease_until IS NULL OR lease_until <= ?)
    ORDER BY updated_at ASC,
             CASE WHEN attempts > 0 THEN 1 ELSE 0 END ASC,
             item_id ASC
    LIMIT 1
""".trimIndent()

private val LEASE_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.RUNNING.name}', leased_by = ?, lease_until = ?, updated_at = ?
    WHERE item_id = ?
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_ID = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE item_id = ?
""".trimIndent()

private val FINISH_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = ?, leased_by = NULL, lease_until = NULL, updated_at = ?
    WHERE item_id = ?
""".trimIndent()

private val RETRY_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
        attempts = attempts + 1,
        leased_by = NULL,
        lease_until = ?,
        updated_at = ?
    WHERE item_id = ? AND status = '${QueueItemStatus.RUNNING.name}'
""".trimIndent()

private val DEAD_LETTER_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.DEAD.name}', leased_by = NULL, lease_until = NULL, updated_at = ?
    WHERE item_id = ? AND status IN ('PENDING', 'RUNNING')
""".trimIndent()

private val LIST_QUEUE_ITEMS = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
    ORDER BY item_id ASC
""".trimIndent()

private val LIST_QUEUE_ITEMS_LIMITED = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ?
    ORDER BY item_id ASC
    LIMIT ?
""".trimIndent()

private val LIST_QUEUE_ITEMS_BY_STATUS = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = ?
    ORDER BY item_id ASC
""".trimIndent()

private val LIST_QUEUE_ITEMS_BY_STATUS_LIMITED = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts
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

private val REQUEUE_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
        attempts = 0,
        leased_by = NULL,
        lease_until = NULL,
        updated_at = ?
    WHERE item_id = ? AND status IN ('${QueueItemStatus.FAILED.name}', '${QueueItemStatus.DEAD.name}')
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

/** Transactional SQLite operations backing [SqliteJournal]'s [dev.suspendo.core.QueueJournal] capability (D18). */
// TooManyFunctions: the store mirrors the QueueJournal surface plus the issue-#106
// failure-policy operations — one helper per SQL statement, by convention.
@Suppress("TooManyFunctions")
internal object SqliteQueueStore {

    // LongParameterList: internal store helper matching QueueJournal.enqueue + clock nowMs.
    @Suppress("LongParameterList")
    fun enqueue(
        connection: Connection,
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        nowMs: Long,
    ): EnqueueResult {
        if (deduplicationKey != null) {
            findByDedup(connection, queueName, deduplicationKey)?.let { return it }
        }
        connection.prepareStatement(INSERT_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setString(2, deduplicationKey)
            stmt.setString(3, payload)
            stmt.setLong(4, nowMs)
            stmt.setLong(5, nowMs)
            stmt.executeUpdate()
        }
        val rawId = connection.createStatement().use { stmt ->
            stmt.executeQuery("SELECT last_insert_rowid()").use { rs ->
                check(rs.next()) { "last_insert_rowid() returned no row" }
                rs.getLong(1)
            }
        }
        val itemId = QueueItemId(rawId)
        val workflowId = queueWorkflowId(queueName, itemId)
        connection.prepareStatement(UPDATE_QUEUE_WORKFLOW_ID).use { stmt ->
            stmt.setString(1, workflowId.value)
            stmt.setLong(2, itemId.value)
            stmt.executeUpdate()
        }
        return EnqueueResult.Accepted(itemId = itemId, workflowId = workflowId)
    }

    // LongParameterList: claim needs queueName, maxConcurrency, workerId, leaseDuration, and clock nowMs.
    @Suppress("LongParameterList")
    fun claimNextItem(
        connection: Connection,
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        nowMs: Long,
    ): QueueItemRecord? {
        if (countActiveRunning(connection, queueName, nowMs) >= maxConcurrency) return null

        val candidateId = findExpiredRunning(connection, queueName, nowMs)
            ?: findNextPending(connection, queueName, nowMs)
            ?: return null

        return connection.leaseCandidate(candidateId, workerId, nowMs, nowMs + leaseDuration.toMillis())
    }

    fun Connection.finishItem(itemId: QueueItemId, status: QueueItemStatus, nowMs: Long) {
        prepareStatement(FINISH_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, status.name)
            stmt.setLong(2, nowMs)
            stmt.setLong(3, itemId.value)
            stmt.executeUpdate()
        }
    }

    /** Returns a RUNNING item to PENDING with attempts+1 and a clock re-claim gate (issue #106). */
    fun Connection.retryItem(itemId: QueueItemId, retryDelay: Duration, nowMs: Long) {
        prepareStatement(RETRY_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, nowMs + retryDelay.toMillis())
            stmt.setLong(2, nowMs)
            stmt.setLong(3, itemId.value)
            stmt.executeUpdate()
        }
    }

    /** Transitions a PENDING or RUNNING item to terminal DEAD (issue #106). */
    fun Connection.deadLetterItem(itemId: QueueItemId, nowMs: Long) {
        prepareStatement(DEAD_LETTER_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, nowMs)
            stmt.setLong(2, itemId.value)
            stmt.executeUpdate()
        }
    }

    /**
     * Returns a terminal FAILED/DEAD item to PENDING with a fresh attempt budget, its
     * lease cleared, and the clock's `updated_at` putting it at the FIFO tail (issue #122).
     * When the guarded UPDATE matched no row, a read-back decides NOT_FOUND vs NOT_TERMINAL.
     */
    fun Connection.requeueItem(itemId: QueueItemId, nowMs: Long): RequeueResult {
        prepareStatement(REQUEUE_QUEUE_ITEM).use { stmt ->
            stmt.setLong(1, nowMs)
            stmt.setLong(2, itemId.value)
            if (stmt.executeUpdate() > 0) return RequeueResult.REQUEUED
        }
        return prepareStatement(SELECT_QUEUE_ITEM_STATUS).use { stmt ->
            stmt.setLong(1, itemId.value)
            stmt.executeQuery().use { rs ->
                if (rs.next()) RequeueResult.NOT_TERMINAL else RequeueResult.NOT_FOUND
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

    private fun countActiveRunning(connection: Connection, queueName: String, nowMs: Long): Int =
        connection.prepareStatement(COUNT_ACTIVE_RUNNING).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setLong(2, nowMs)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    // LongParameterList: internal SQLite lease update helper.
    @Suppress("LongParameterList")
    private fun Connection.leaseCandidate(
        candidateId: Long,
        workerId: String,
        nowMs: Long,
        leaseUntilMs: Long,
    ): QueueItemRecord? {
        prepareStatement(LEASE_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, workerId)
            stmt.setLong(2, leaseUntilMs)
            stmt.setLong(3, nowMs)
            stmt.setLong(4, candidateId)
            stmt.executeUpdate()
        }
        return prepareStatement(SELECT_QUEUE_ITEM_BY_ID).use { stmt ->
            stmt.setLong(1, candidateId)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.toQueueItemRecord() else null }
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

    private fun findByDedup(
        connection: Connection,
        queueName: String,
        deduplicationKey: String,
    ): EnqueueResult.Duplicate? =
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

    private fun findExpiredRunning(connection: Connection, queueName: String, nowMs: Long): Long? =
        connection.prepareStatement(SELECT_EXPIRED_RUNNING).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setLong(2, nowMs)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong("item_id") else null }
        }

    private fun findNextPending(connection: Connection, queueName: String, nowMs: Long): Long? =
        connection.prepareStatement(SELECT_NEXT_PENDING).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setLong(2, nowMs)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getLong("item_id") else null }
        }
}

private fun ResultSet.toQueueItemRecord(): QueueItemRecord {
    val leaseUntilRaw = getLong("lease_until")
    val leaseUntil = if (wasNull()) null else Instant.ofEpochMilli(leaseUntilRaw)
    return QueueItemRecord(
        itemId = QueueItemId(getLong("item_id")),
        queueName = getString("queue_name"),
        deduplicationKey = getString("deduplication_key"),
        workflowId = WorkflowId(getString("workflow_id")),
        payload = getString("payload"),
        status = QueueItemStatus.valueOf(getString("status")),
        leasedBy = getString("leased_by"),
        leaseUntil = leaseUntil,
        enqueuedAt = Instant.ofEpochMilli(getLong("enqueued_at")),
        attempts = getInt("attempts"),
    )
}
