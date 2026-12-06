package dev.suspendo.postgres

import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitStatus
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
import java.time.OffsetDateTime
import java.time.ZoneOffset

private val SELECT_WORKFLOW_HEADER_STATUS_FOR_UPDATE =
    "SELECT status FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val INSERT_UPDATE = """
    INSERT INTO $SIGNALS_TABLE_NAME (workflow_id, signal_name, idempotency_key, payload, status, received_at, expires_at)
    VALUES (?, ?, ?, CAST(? AS jsonb), '${SignalStatus.PENDING.name}', now(), ?)
    ON CONFLICT (workflow_id, signal_name, idempotency_key) WHERE idempotency_key IS NOT NULL
    DO NOTHING
    RETURNING signal_id
""".trimIndent()

private val SELECT_UPDATE_ID_BY_KEY = """
    SELECT signal_id
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ? AND signal_name = ? AND idempotency_key = ?
""".trimIndent()

private val RECORD_UPDATE_REPLY = """
    UPDATE $SIGNAL_WAITS_TABLE_NAME
    SET reply_payload = CAST(? AS jsonb), replied_at = now()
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

/** Parameter bundle for [PostgresUpdateStore.send]. */
internal data class PostgresSendUpdateWrite(
    val workflowId: WorkflowId,
    val updateName: String,
    val payload: String?,
    val idempotencyKey: String?,
    val expiresAt: Instant?,
)

/** Parameter bundle for [PostgresUpdateStore.recordReply]. */
internal data class PostgresUpdateReplyWrite(
    val workflowId: WorkflowId,
    val waitName: String,
    val replyPayload: String?,
)

/** SQL persistence helpers for [PostgresJournal]'s [UpdateJournal] implementation (D19). */
internal object PostgresUpdateStore {

    /** Terminal check, dedup on the D17 partial unique index, and the `expires_at`-bounded insert (D19). */
    internal fun send(
        connection: Connection,
        journal: UpdateJournal,
        write: PostgresSendUpdateWrite,
    ): SendUpdateResult {
        if (connection.isTerminalWorkflow(write.workflowId)) {
            return SendUpdateResult.WorkflowAlreadyTerminal(write.workflowId)
        }
        val insertedId = connection.prepareStatement(INSERT_UPDATE).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.updateName)
            statement.setString(3, write.idempotencyKey)
            statement.setString(4, write.payload)
            if (write.expiresAt != null) {
                statement.setObject(5, OffsetDateTime.ofInstant(write.expiresAt, ZoneOffset.UTC))
            } else {
                statement.setNull(5, Types.TIMESTAMP_WITH_TIMEZONE)
            }
            statement.executeQuery().use { rows -> if (rows.next()) rows.getLong("signal_id") else null }
        }
        val updateId = insertedId
            ?: connection.findUpdateIdByKey(write.workflowId, write.updateName, checkNotNull(write.idempotencyKey))
        return toSendUpdateResult(updateId, insertedId != null, journal)
    }

    /** First reply wins onto the resolved wait row; replays land on `ALREADY_REPLIED` untouched (D2/D19). */
    internal fun recordReply(connection: Connection, write: PostgresUpdateReplyWrite): UpdateReplyStatus {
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
            statement.setString(2, write.workflowId.value)
            statement.setString(3, write.waitName)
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

    private fun toSendUpdateResult(updateId: Long, inserted: Boolean, journal: UpdateJournal): SendUpdateResult =
        if (inserted) {
            SendUpdateResult.Accepted(updateId, UpdateHandle(updateId, journal))
        } else {
            SendUpdateResult.Duplicate(updateId, UpdateHandle(updateId, journal))
        }
}

private fun Connection.isTerminalWorkflow(workflowId: WorkflowId): Boolean =
    prepareStatement(SELECT_WORKFLOW_HEADER_STATUS_FOR_UPDATE).use { statement ->
        statement.setString(1, workflowId.value)
        statement.executeQuery().use { rows ->
            rows.next() && rows.getString("status") in TERMINAL_WORKFLOW_STATUSES
        }
    }

private fun Connection.findUpdateIdByKey(workflowId: WorkflowId, updateName: String, idempotencyKey: String): Long =
    prepareStatement(SELECT_UPDATE_ID_BY_KEY).use { statement ->
        statement.setString(1, workflowId.value)
        statement.setString(2, updateName)
        statement.setString(3, idempotencyKey)
        statement.executeQuery().use { rows ->
            check(rows.next()) {
                "update deduplication conflict for ($workflowId, $updateName, $idempotencyKey) found no existing row"
            }
            rows.getLong("signal_id")
        }
    }

private fun ResultSet.toUpdateReplyLookup(): UpdateReplyLookup {
    val waitName = getString("consumed_by_wait")
    val repliedAt = getObject("replied_at", OffsetDateTime::class.java)?.toInstant()
    if (waitName == null || repliedAt == null) return UpdateReplyLookup.Awaiting
    return UpdateReplyLookup.Replied(
        UpdateReplyRecord(
            updateId = getLong("signal_id"),
            workflowId = WorkflowId(getString("workflow_id")),
            waitName = waitName,
            replyPayload = getString("reply_payload")?.let(::unwrapRawPayload), // callers read the exact reply (issue #191)
            repliedAt = repliedAt,
        ),
    )
}
