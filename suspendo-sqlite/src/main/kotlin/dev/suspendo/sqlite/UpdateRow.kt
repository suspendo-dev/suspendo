package dev.suspendo.sqlite

import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.UpdateHandle
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyRecord
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant

private val SELECT_WORKFLOW_HEADER_STATUS_FOR_UPDATE =
    "SELECT status FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val INSERT_UPDATE = """
    INSERT INTO $SIGNALS_TABLE_NAME (workflow_id, signal_name, idempotency_key, payload, status, received_at, expires_at)
    VALUES (?, ?, ?, ?, '${SignalStatus.PENDING.name}', ?, ?)
""".trimIndent()

private const val SELECT_LAST_INSERT_ROWID = "SELECT last_insert_rowid() AS signal_id"

private val SELECT_UPDATE_ID_BY_KEY = """
    SELECT signal_id
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ? AND signal_name = ? AND idempotency_key = ?
""".trimIndent()

/**
 * The D24 start claim (the D16 exactly-once pattern): inserts the `RUNNING` run-header
 * row only when none exists, answering whether **this transaction** created it — the
 * arm decider of [SqliteUpdateStore.sendWithStart]. A pruned id (no row) starts again;
 * an existing header of any status conflicts to "not claimed".
 */
private val INSERT_WORKFLOW_HEADER_IF_ABSENT = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at)
    VALUES (?, '${StepStatus.RUNNING.name}', ?)
    ON CONFLICT (workflow_id) DO NOTHING
""".trimIndent()

private val RECORD_UPDATE_REPLY = """
    UPDATE $SIGNAL_WAITS_TABLE_NAME
    SET reply_payload = ?, replied_at = ?
    WHERE workflow_id = ? AND wait_name = ?
      AND status = '${SignalWaitStatus.RESOLVED.name}'
      AND replied_at IS NULL
""".trimIndent()

private val LOOKUP_UPDATE_REPLY = """
    SELECT s.signal_id, s.workflow_id, s.consumed_by_wait, w.reply_payload, w.replied_at
    FROM $SIGNALS_TABLE_NAME s
    LEFT JOIN $SIGNAL_WAITS_TABLE_NAME w
        ON w.workflow_id = s.workflow_id AND w.wait_name = s.consumed_by_wait
    WHERE s.signal_id = ?
""".trimIndent()

private val TERMINAL_WORKFLOW_STATUSES = setOf("COMPLETED", "FAILED")

/** Column names added by the D19 upgrade; their absence marks a pre-V7 signal schema. */
internal const val UPDATE_REPLY_PAYLOAD_COLUMN: String = "reply_payload"

/** Column names added by the D19 upgrade; their absence marks a pre-V7 signal schema. */
internal const val UPDATE_REPLIED_AT_COLUMN: String = "replied_at"

/** Column names added by the D19 upgrade; their absence marks a pre-V7 signal schema. */
internal const val SIGNAL_EXPIRES_AT_COLUMN: String = "expires_at"

/** Parameter bundle for [SqliteUpdateStore.send]. */
internal data class SqliteSendUpdateWrite(
    val workflowId: WorkflowId,
    val updateName: String,
    val payload: String?,
    val idempotencyKey: String?,
    val expiresAt: Instant?,
    val nowMs: Long,
)

/** Parameter bundle for [SqliteUpdateStore.recordReply]. */
internal data class SqliteUpdateReplyWrite(
    val workflowId: WorkflowId,
    val waitName: String,
    val replyPayload: String?,
    val nowMs: Long,
)

/** SQLite persistence helpers for [SqliteJournal]'s [dev.suspendo.core.UpdateJournal] implementation (D19). */
internal object SqliteUpdateStore {

    /** Terminal check, dedup on the D17 partial unique index, and the `expires_at`-bounded insert (D19). */
    internal fun send(connection: Connection, journal: UpdateJournal, write: SqliteSendUpdateWrite): SendUpdateResult {
        if (connection.isTerminalWorkflow(write.workflowId)) {
            return SendUpdateResult.WorkflowAlreadyTerminal(write.workflowId)
        }
        val duplicateId = write.idempotencyKey?.let { key ->
            connection.findUpdateIdByKey(write.workflowId, write.updateName, key)
        }
        if (duplicateId != null) {
            return SendUpdateResult.Duplicate(duplicateId, UpdateHandle(duplicateId, journal))
        }
        val updateId = connection.insertUpdate(write)
        return SendUpdateResult.Accepted(updateId, UpdateHandle(updateId, journal))
    }

    /**
     * The D24 update-with-start transaction, in the fixed local order — terminal check →
     * header claim → update insert (the single `BEGIN IMMEDIATE` write serializes the
     * whole decision on SQLite): the D17 terminal check verbatim; the
     * [D16][INSERT_WORKFLOW_HEADER_IF_ABSENT] claim deciding the arm; the D19 dedup
     * pre-select and insert unchanged. On the claimed header every outcome is
     * [SendUpdateWithStartResult.Started] — the body runs regardless of a keyed dedup
     * hit, since the claim already committed; a claim loser gets byte-for-byte [send]
     * semantics ([SendUpdateWithStartResult.Buffered] or the keyed dedup's
     * [SendUpdateWithStartResult.Duplicate]), the loser's terminal re-read being folded
     * into the claim decision the serialized write makes atomic.
     */
    internal fun sendWithStart(
        connection: Connection,
        journal: UpdateJournal,
        write: SqliteSendUpdateWrite,
    ): SendUpdateWithStartResult {
        if (connection.isTerminalWorkflow(write.workflowId)) {
            return SendUpdateWithStartResult.WorkflowAlreadyTerminal(write.workflowId)
        }
        val claimed = connection.insertWorkflowHeaderIfAbsent(write.workflowId, write.nowMs)
        val duplicateId = write.idempotencyKey?.let { key ->
            connection.findUpdateIdByKey(write.workflowId, write.updateName, key)
        }
        val updateId = duplicateId ?: connection.insertUpdate(write)
        val handle = UpdateHandle(updateId, journal)
        return when {
            claimed -> SendUpdateWithStartResult.Started(updateId, handle)
            duplicateId != null -> SendUpdateWithStartResult.Duplicate(updateId, handle)
            else -> SendUpdateWithStartResult.Buffered(updateId, handle)
        }
    }

    /** First reply wins onto the resolved wait row; replays land on `ALREADY_REPLIED` untouched (D2/D19). */
    internal fun recordReply(connection: Connection, write: SqliteUpdateReplyWrite): UpdateReplyStatus {
        val replyable = connection.prepareStatement(SELECT_WAIT).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.waitName)
            statement.executeQuery().use { rows ->
                rows.next() && SignalRowCodec.parseWaitStatus(rows.getString("status")) == SignalWaitStatus.RESOLVED
            }
        }
        if (!replyable) {
            return UpdateReplyStatus.NO_WAIT
        }
        val written = connection.prepareStatement(RECORD_UPDATE_REPLY).use { statement ->
            statement.setString(1, write.replyPayload)
            statement.setLong(2, write.nowMs)
            statement.setString(3, write.workflowId.value)
            statement.setString(4, write.waitName)
            statement.executeUpdate()
        }
        return if (written == 1) UpdateReplyStatus.RECORDED else UpdateReplyStatus.ALREADY_REPLIED
    }

    /**
     * Joins the update through `consumed_by_wait` to the replying wait row and answers
     * the widened D20 poller contract: [UpdateReplyLookup.Replied] once the reply is
     * durable, [UpdateReplyLookup.Awaiting] while the row exists but carries none
     * (unconsumed, or consumed-but-unanswered), [UpdateReplyLookup.Missing] when no
     * row exists — the retention-pruned "vanished after seen" case (D20).
     */
    internal fun lookupReply(connection: Connection, updateId: Long): UpdateReplyLookup =
        connection.prepareStatement(LOOKUP_UPDATE_REPLY).use { statement ->
            statement.setLong(1, updateId)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.toUpdateReplyLookup() else UpdateReplyLookup.Missing
            }
        }
}

private fun Connection.isTerminalWorkflow(workflowId: WorkflowId): Boolean =
    prepareStatement(SELECT_WORKFLOW_HEADER_STATUS_FOR_UPDATE).use { statement ->
        statement.setString(1, workflowId.value)
        statement.executeQuery().use { rows ->
            rows.next() && rows.getString("status") in TERMINAL_WORKFLOW_STATUSES
        }
    }

/** The D24 claim: `executeUpdate() == 1` answers whether this transaction created the header. */
private fun Connection.insertWorkflowHeaderIfAbsent(workflowId: WorkflowId, nowMs: Long): Boolean =
    prepareStatement(INSERT_WORKFLOW_HEADER_IF_ABSENT).use { statement ->
        statement.setString(1, workflowId.value)
        statement.setLong(2, nowMs)
        statement.executeUpdate() == 1
    }

/** The D19 insert plus the `last_insert_rowid()` read-back, shared by [SqliteUpdateStore.send] and `sendWithStart`. */
private fun Connection.insertUpdate(write: SqliteSendUpdateWrite): Long {
    prepareStatement(INSERT_UPDATE).use { statement ->
        statement.setString(1, write.workflowId.value)
        statement.setString(2, write.updateName)
        statement.setString(3, write.idempotencyKey)
        statement.setString(4, write.payload)
        statement.setLong(5, write.nowMs)
        if (write.expiresAt != null) {
            statement.setLong(6, write.expiresAt.toEpochMilli())
        } else {
            statement.setNull(6, Types.INTEGER)
        }
        statement.executeUpdate()
    }
    return prepareStatement(SELECT_LAST_INSERT_ROWID).use { statement ->
        statement.executeQuery().use { rows ->
            check(rows.next()) { "last_insert_rowid() returned no row after update insert" }
            rows.getLong("signal_id")
        }
    }
}

private fun Connection.findUpdateIdByKey(workflowId: WorkflowId, updateName: String, idempotencyKey: String): Long? =
    prepareStatement(SELECT_UPDATE_ID_BY_KEY).use { statement ->
        statement.setString(1, workflowId.value)
        statement.setString(2, updateName)
        statement.setString(3, idempotencyKey)
        statement.executeQuery().use { rows -> if (rows.next()) rows.getLong("signal_id") else null }
    }

private fun ResultSet.toUpdateReplyLookup(): UpdateReplyLookup {
    val waitName = getString("consumed_by_wait")
    val repliedAt = (getObject("replied_at") as? Number)?.toLong()?.let(Instant::ofEpochMilli)
    if (waitName == null || repliedAt == null) return UpdateReplyLookup.Awaiting
    return UpdateReplyLookup.Replied(
        UpdateReplyRecord(
            updateId = getLong("signal_id"),
            workflowId = WorkflowId(getString("workflow_id")),
            waitName = waitName,
            replyPayload = getString("reply_payload"),
            repliedAt = repliedAt,
        ),
    )
}
