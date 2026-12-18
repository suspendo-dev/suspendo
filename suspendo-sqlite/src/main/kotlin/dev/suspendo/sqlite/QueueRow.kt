package dev.suspendo.sqlite

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueWorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Duration
import java.time.Instant

internal const val QUEUE_ITEMS_TABLE_NAME: String = "suspendo_queue_items"

/** The `attempts` column added by the failure policy (issue #106); its absence marks a pre-0.5 table. */
internal const val QUEUE_ATTEMPTS_COLUMN: String = "attempts"

/** The `priority` column added by the queue controls (D22, issue #167); its absence marks a pre-0.8 table. */
internal const val QUEUE_PRIORITY_COLUMN: String = "priority"

/** The `claimed_at` column added by the queue controls (D22, issue #167); its absence marks a pre-0.8 table. */
internal const val QUEUE_CLAIMED_AT_COLUMN: String = "claimed_at"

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
        $QUEUE_ATTEMPTS_COLUMN          INTEGER NOT NULL DEFAULT 0,
        $QUEUE_PRIORITY_COLUMN         INTEGER NOT NULL DEFAULT 0,
        $QUEUE_CLAIMED_AT_COLUMN       INTEGER NULL
    )
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_DEDUP = """
    SELECT item_id, workflow_id
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND deduplication_key = ?
""".trimIndent()

private val INSERT_QUEUE_ITEM = """
    INSERT INTO $QUEUE_ITEMS_TABLE_NAME
        (queue_name, deduplication_key, workflow_id, payload, status, priority, enqueued_at, updated_at)
    VALUES (?, ?, '', ?, '${QueueItemStatus.PENDING.name}', ?, ?, ?)
""".trimIndent()

private val UPDATE_QUEUE_WORKFLOW_ID = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME SET workflow_id = ? WHERE item_id = ?
""".trimIndent()

private val COUNT_ACTIVE_RUNNING = """
    SELECT COUNT(*)
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE queue_name = ? AND status = '${QueueItemStatus.RUNNING.name}' AND lease_until > ?
""".trimIndent()

/**
 * The expired-lease adoption half of the claim. The `NOT EXISTS` anti-join
 * (issue #242 — the queue analogue of the stepped claim's #60/#176 guard,
 * [CLAIM_CANDIDATE] being its stepped twin) excludes every candidate whose
 * run-header is terminal — COMPLETED or FAILED (one PK probe per candidate,
 * so the scan stays on the `suspendo_queue_items_running` index): a killed
 * queue run's item stays RUNNING with an expiring lease, and without the
 * guard a fresh invocation would adopt it, re-execute the handler, and undo
 * the kill at the invocation boundary. Only `AdminWriteOps.retry` reopens the
 * header and with it the item. Rows without a header are headerless and stay
 * claimable (pre-#60 first-run semantics, unchanged).
 */
internal val SELECT_EXPIRED_RUNNING = """
    SELECT q.item_id
    FROM $QUEUE_ITEMS_TABLE_NAME q
    WHERE q.queue_name = ?
      AND q.status = '${QueueItemStatus.RUNNING.name}'
      AND (q.lease_until IS NULL OR q.lease_until <= ?)
      AND NOT EXISTS (
          SELECT 1 FROM $WORKFLOW_TABLE_NAME w
          WHERE w.workflow_id = q.workflow_id
            AND w.status IN ('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')
      )
    ORDER BY q.item_id ASC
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
      AND (lease_until IS NULL OR lease_until <= ?)
    ORDER BY priority DESC,
             updated_at ASC,
             CASE WHEN attempts > 0 THEN 1 ELSE 0 END ASC,
             item_id ASC
    LIMIT 1
""".trimIndent()

private val LEASE_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.RUNNING.name}', leased_by = ?, lease_until = ?, claimed_at = ?, updated_at = ?
    WHERE item_id = ?
""".trimIndent()

private val SELECT_QUEUE_ITEM_BY_ID = """
    SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, leased_by, lease_until, enqueued_at, attempts, priority, claimed_at
    FROM $QUEUE_ITEMS_TABLE_NAME
    WHERE item_id = ?
""".trimIndent()

private val FINISH_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = ?, leased_by = NULL, lease_until = NULL, updated_at = ?
    WHERE item_id = ? AND status IN ('PENDING', 'RUNNING')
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

/**
 * The yield-park twin of [RETRY_QUEUE_ITEM] (issue #216): identical mechanics
 * minus the attempt increment — a durable wait is not a failure, so the
 * failure counter must not advance while the item parks.
 */
private val PARK_QUEUE_ITEM = """
    UPDATE $QUEUE_ITEMS_TABLE_NAME
    SET status = '${QueueItemStatus.PENDING.name}',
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
    SET status = '${QueueItemStatus.DEAD.name}', leased_by = NULL, lease_until = NULL, updated_at = ?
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
    WHERE queue_name = ? AND claimed_at > ?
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

/** The pause controls table provisioned by the resource DDL (issue #291). */
internal const val QUEUE_CONTROLS_TABLE_NAME: String = "suspendo_queue_controls"

/**
 * The persisted pause flag (issue #291): one row per paused (or once-paused)
 * queue. `no rows` — absent row — reads as not paused, so never-paused queues
 * need no row.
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
    ON CONFLICT (queue_name) DO UPDATE SET paused = excluded.paused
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
        priority: Int,
        maxDepth: Long?,
        nowMs: Long,
    ): EnqueueResult {
        if (deduplicationKey != null) {
            findByDedup(connection, queueName, deduplicationKey)?.let { return it }
        }
        // Bounded-depth gate (D22, issue #167): this store only ever runs inside the
        // journal's single-writer `write {}` transaction, so the count-then-insert is
        // atomic — the serialized writers cannot both observe a pre-insert count below
        // the cap. A null cap keeps today's path byte-identical.
        if (maxDepth != null) {
            val currentDepth = queueDepth(connection, queueName)
            if (currentDepth >= maxDepth) {
                return EnqueueResult.Refused(
                    queueName = queueName,
                    maxDepth = maxDepth,
                    currentDepth = currentDepth,
                )
            }
        }
        connection.prepareStatement(INSERT_QUEUE_ITEM).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setString(2, deduplicationKey)
            stmt.setString(3, payload)
            stmt.setInt(4, priority)
            stmt.setLong(5, nowMs)
            stmt.setLong(6, nowMs)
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

    // LongParameterList: claim needs queueName, maxConcurrency, workerId, leaseDuration, the rate cap, and clock nowMs.
    @Suppress("LongParameterList")
    fun claimNextItem(
        connection: Connection,
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
        nowMs: Long,
    ): QueueItemRecord? {
        // The operator pause gate (issue #291): read inside the same single-writer
        // transaction as the whole claim, before the concurrency and rate gates — a
        // paused queue claims nothing (its parked items wait unclaimed too), while
        // in-flight RUNNING items keep their leases and their verdict writes.
        // Dispatch rate gate (D22, issue #167): the trailing one-second window is
        // judged on the journal's injected Clock inside the same single-writer
        // transaction as the claim itself — exact for this embedded backend.
        val gated = isPaused(connection, queueName) ||
            countActiveRunning(connection, queueName, nowMs) >= maxConcurrency ||
            (maxLaunchesPerSecond != null && countRecentLaunches(connection, queueName, nowMs) >= maxLaunchesPerSecond)
        if (gated) return null

        val candidateId = findExpiredRunning(connection, queueName, nowMs)
            ?: findNextPending(connection, queueName, nowMs)
            ?: return null

        return connection.leaseCandidate(candidateId, workerId, nowMs, nowMs + leaseDuration.toMillis())
    }

    /** Writes a consumer verdict; a no-op on an already-terminal item (issue #243 finding 1). */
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

    /**
     * Parks a RUNNING item to PENDING with its attempt budget untouched and a
     * clock re-claim gate (issue #216) — [retryItem][Connection.retryItem] minus the increment.
     */
    fun Connection.parkItem(itemId: QueueItemId, retryDelay: Duration, nowMs: Long) {
        prepareStatement(PARK_QUEUE_ITEM).use { stmt ->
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
     * Dead-letters the item only when it is currently PENDING (issue #245) — the
     * kill seam's best-effort verdict for the parked item derived from the
     * workflow id. Unknown ids and any non-PENDING status match no row and are
     * the tolerated no-ops; the guarded UPDATE commits in the caller's
     * single-writer transaction together with the header verdict.
     */
    fun Connection.deadLetterPendingItem(itemId: QueueItemId, nowMs: Long) {
        prepareStatement(KILL_DEAD_LETTER_QUEUE_ITEM).use { stmt ->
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

    /**
     * Pauses claiming in [queueName] (issue #291): `false` when the database holds no
     * trace of the queue — no item row in any status and no control row — `true` once
     * the flag is set (idempotent). This store only ever runs inside the journal's
     * single-writer `write {}` transaction, the same serialization the claim uses, so
     * no claim reads a stale flag.
     */
    fun pauseQueue(connection: Connection, queueName: String): Boolean =
        withKnownQueue(connection, queueName) { upsertPaused(connection, queueName, paused = true) }

    /**
     * Clears [queueName]'s pause flag (issue #291): `false` unknown by the same rule
     * as [pauseQueue], `true` once cleared (idempotent on a not-paused queue).
     */
    fun resumeQueue(connection: Connection, queueName: String): Boolean =
        withKnownQueue(connection, queueName) { upsertPaused(connection, queueName, paused = false) }

    /** The persisted pause flag read (issue #291): an absent row reads as not paused. */
    fun isPaused(connection: Connection, queueName: String): Boolean =
        connection.prepareStatement(SELECT_QUEUE_PAUSED).use { stmt ->
            stmt.setString(1, queueName)
            stmt.executeQuery().use { rs -> rs.next() && rs.getInt("paused") == 1 }
        }

    /** Runs [block] for a known queue and reports whether the queue was known (issue #291). */
    private fun withKnownQueue(connection: Connection, queueName: String, block: () -> Unit): Boolean {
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
            stmt.setInt(2, if (paused) 1 else 0)
            stmt.executeUpdate()
        }
    }

    private fun countActiveRunning(connection: Connection, queueName: String, nowMs: Long): Int =
        connection.prepareStatement(COUNT_ACTIVE_RUNNING).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setLong(2, nowMs)
            stmt.executeQuery().use { rs -> if (rs.next()) rs.getInt(1) else 0 }
        }

    /** Launches in the trailing one-second window, judged on the injected clock (D22). */
    private fun countRecentLaunches(connection: Connection, queueName: String, nowMs: Long): Int =
        connection.prepareStatement(COUNT_RECENT_LAUNCHES).use { stmt ->
            stmt.setString(1, queueName)
            stmt.setLong(2, nowMs - 1_000L)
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
            stmt.setLong(4, nowMs)
            stmt.setLong(5, candidateId)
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
    val claimedAtRaw = getLong("claimed_at")
    val claimedAt = if (wasNull()) null else Instant.ofEpochMilli(claimedAtRaw)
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
        priority = getInt("priority"),
        claimedAt = claimedAt,
    )
}
