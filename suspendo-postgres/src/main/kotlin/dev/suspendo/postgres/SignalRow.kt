package dev.suspendo.postgres

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.sql.Types
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Name of the signals table created by [SIGNALS_DDL_RESOURCE] (D17). */
internal const val SIGNALS_TABLE_NAME: String = "suspendo_signals"

/** Name of the signal-waits table created by [SIGNALS_DDL_RESOURCE] (D17). */
internal const val SIGNAL_WAITS_TABLE_NAME: String = "suspendo_signal_waits"

private val SELECT_WORKFLOW_HEADER_STATUS =
    "SELECT status FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val INSERT_SIGNAL = """
    INSERT INTO $SIGNALS_TABLE_NAME (workflow_id, signal_name, idempotency_key, payload, status, received_at)
    VALUES (?, ?, ?, CAST(? AS jsonb), '${SignalStatus.PENDING.name}', now())
    ON CONFLICT (workflow_id, signal_name, idempotency_key) WHERE idempotency_key IS NOT NULL
    DO NOTHING
    RETURNING signal_id
""".trimIndent()

private val SELECT_SIGNAL_ID_BY_KEY = """
    SELECT signal_id
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ? AND signal_name = ? AND idempotency_key = ?
""".trimIndent()

private val INSERT_WAIT_IF_ABSENT = """
    INSERT INTO $SIGNAL_WAITS_TABLE_NAME (workflow_id, wait_name, signal_name, deadline, status)
    VALUES (?, ?, ?, ?, '${SignalWaitStatus.WAITING.name}')
    ON CONFLICT (workflow_id, wait_name) DO NOTHING
""".trimIndent()

/** Wait-row read shared by the D17 machinery and the D19 reply recording (UpdateRow.kt). */
internal val SELECT_WAIT = """
    SELECT workflow_id, wait_name, signal_name, deadline, status, resolved_payload
    FROM $SIGNAL_WAITS_TABLE_NAME
    WHERE workflow_id = ? AND wait_name = ?
""".trimIndent()

private val LOCK_WAIT = "$SELECT_WAIT FOR UPDATE"

// D19: a PENDING row whose expires_at has passed (DB clock) is terminal — the claim
// skips it, so an expired update is never consumed late. Signals keep expires_at NULL.
private val CLAIM_EARLIEST_PENDING_SIGNAL = """
    SELECT signal_id, payload
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ? AND signal_name = ? AND status = '${SignalStatus.PENDING.name}'
      AND (expires_at IS NULL OR expires_at > now())
    ORDER BY signal_id ASC
    FOR UPDATE SKIP LOCKED
    LIMIT 1
""".trimIndent()

private val MARK_SIGNAL_CONSUMED = """
    UPDATE $SIGNALS_TABLE_NAME
    SET status = '${SignalStatus.CONSUMED.name}', consumed_at = now(), consumed_by_wait = ?
    WHERE signal_id = ?
""".trimIndent()

private val RESOLVE_WAIT = """
    UPDATE $SIGNAL_WAITS_TABLE_NAME
    SET status = '${SignalWaitStatus.RESOLVED.name}', resolved_payload = CAST(? AS jsonb)
    WHERE workflow_id = ? AND wait_name = ?
""".trimIndent()

private val TIMEOUT_WAIT_IF_DUE = """
    UPDATE $SIGNAL_WAITS_TABLE_NAME
    SET status = '${SignalWaitStatus.TIMED_OUT.name}'
    WHERE workflow_id = ? AND wait_name = ?
      AND status = '${SignalWaitStatus.WAITING.name}'
      AND deadline IS NOT NULL
      AND deadline <= ?
      AND deadline <= now()
""".trimIndent()

// D19: the wakeup arm ignores PENDING rows past their expires_at (DB clock) — an
// expired update must not wake a wait that can never consume it.
private val POLL_DUE_SIGNAL_WAITS = """
    SELECT w.workflow_id, w.wait_name, w.signal_name, w.deadline, w.status, w.resolved_payload
    FROM $SIGNAL_WAITS_TABLE_NAME w
    WHERE w.status = '${SignalWaitStatus.WAITING.name}'
      AND (
          EXISTS (
              SELECT 1 FROM $SIGNALS_TABLE_NAME s
              WHERE s.workflow_id = w.workflow_id
                AND s.signal_name = w.signal_name
                AND s.status = '${SignalStatus.PENDING.name}'
                AND (s.expires_at IS NULL OR s.expires_at > now())
          )
          OR (w.deadline IS NOT NULL AND w.deadline <= ? AND w.deadline <= now())
      )
    ORDER BY w.workflow_id ASC, w.wait_name ASC
""".trimIndent()

private val LIST_SIGNALS_ALL = """
    SELECT signal_id, workflow_id, signal_name, idempotency_key, payload, status, consumed_by_wait
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ?
    ORDER BY signal_id ASC
""".trimIndent()

private val LIST_SIGNALS_BY_NAME = """
    SELECT signal_id, workflow_id, signal_name, idempotency_key, payload, status, consumed_by_wait
    FROM $SIGNALS_TABLE_NAME
    WHERE workflow_id = ? AND signal_name = ?
    ORDER BY signal_id ASC
""".trimIndent()

/** Parameter bundle for [PostgresSignalStore.send]. */
internal data class SendSignalWrite(
    val workflowId: WorkflowId,
    val signalName: String,
    val payload: String?,
    val idempotencyKey: String?,
)

/** Parameter bundle for [PostgresSignalStore.resolveOrRegisterWait]. */
internal data class WaitResolutionWrite(
    val ref: SignalWaitRef,
    val signalName: String,
    val deadline: Instant?,
    val now: Instant,
)

/** Status parsers extracted so corrupt-row validation is unit-testable without Postgres. */
internal object SignalRowCodec {
    internal fun parseSignalStatus(raw: String?): SignalStatus =
        SignalStatus.entries.firstOrNull { it.name == raw }
            ?: error("corrupt signal row: unknown status '$raw'")

    internal fun parseWaitStatus(raw: String?): SignalWaitStatus =
        SignalWaitStatus.entries.firstOrNull { it.name == raw }
            ?: error("corrupt signal wait row: unknown status '$raw'")
}

private val TERMINAL_WORKFLOW_STATUSES = setOf(StepStatus.COMPLETED.name, StepStatus.FAILED.name)

/** SQL persistence helpers for [PostgresJournal]'s [dev.suspendo.core.SignalJournal] implementation (D17). */
internal object PostgresSignalStore {

    internal fun send(connection: Connection, write: SendSignalWrite): SendSignalResult {
        if (connection.isTerminalWorkflow(write.workflowId)) {
            return SendSignalResult.WorkflowAlreadyTerminal(write.workflowId)
        }
        val insertedId = connection.prepareStatement(INSERT_SIGNAL).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.signalName)
            statement.setString(3, write.idempotencyKey)
            statement.setString(4, write.payload)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getLong("signal_id") else null }
        }
        return if (insertedId != null) {
            SendSignalResult.Accepted(insertedId)
        } else {
            SendSignalResult.Duplicate(connection.findSignalIdByKey(write))
        }
    }

    internal fun lookupWait(connection: Connection, ref: SignalWaitRef): SignalWaitRecord? =
        connection.prepareStatement(SELECT_WAIT).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.waitName)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toSignalWaitRecord() else null }
        }

    internal fun resolveOrRegisterWait(connection: Connection, write: WaitResolutionWrite): SignalWaitRecord {
        connection.prepareStatement(INSERT_WAIT_IF_ABSENT).use { statement ->
            statement.setString(1, write.ref.workflowId.value)
            statement.setString(2, write.ref.waitName)
            statement.setString(3, write.signalName)
            if (write.deadline != null) {
                statement.setObject(4, OffsetDateTime.ofInstant(write.deadline, ZoneOffset.UTC))
            } else {
                statement.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE)
            }
            statement.executeUpdate()
        }
        val locked = connection.prepareStatement(LOCK_WAIT).use { statement ->
            statement.setString(1, write.ref.workflowId.value)
            statement.setString(2, write.ref.waitName)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "signal wait row for ${write.ref} disappeared after insert" }
                rows.toSignalWaitRecord()
            }
        }
        if (locked.status != SignalWaitStatus.WAITING) {
            return locked
        }
        val claimed = claimPendingSignal(connection, locked)
        if (claimed != null) {
            return claimed
        }
        return if (tryTimeoutWait(connection, locked, write.now)) {
            locked.copy(status = SignalWaitStatus.TIMED_OUT)
        } else {
            locked
        }
    }

    internal fun pollDueWaits(connection: Connection, now: Instant): List<SignalWaitRecord> =
        connection.prepareStatement(POLL_DUE_SIGNAL_WAITS).use { statement ->
            statement.setObject(1, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toSignalWaitRecord()) }
            }
        }

    internal fun listSignals(
        connection: Connection,
        workflowId: WorkflowId,
        signalName: String?,
    ): List<SignalRecord> {
        val sql = if (signalName == null) LIST_SIGNALS_ALL else LIST_SIGNALS_BY_NAME
        return connection.prepareStatement(sql).use { statement ->
            statement.setString(1, workflowId.value)
            if (signalName != null) statement.setString(2, signalName)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toSignalRecord()) }
            }
        }
    }

    private fun claimPendingSignal(connection: Connection, wait: SignalWaitRecord): SignalWaitRecord? {
        val pending = connection.prepareStatement(CLAIM_EARLIEST_PENDING_SIGNAL).use { statement ->
            statement.setString(1, wait.ref.workflowId.value)
            statement.setString(2, wait.signalName)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.getLong("signal_id") to rows.getString("payload") else null
            }
        } ?: return null
        val (signalId, payload) = pending
        connection.prepareStatement(MARK_SIGNAL_CONSUMED).use { statement ->
            statement.setString(1, wait.ref.waitName)
            statement.setLong(2, signalId)
            statement.executeUpdate()
        }
        connection.prepareStatement(RESOLVE_WAIT).use { statement ->
            // the stored text is copied column-to-column, bound as stored — unwrapping
            // it first would put non-JSON text into the jsonb column (issue #191)
            statement.setString(1, payload)
            statement.setString(2, wait.ref.workflowId.value)
            statement.setString(3, wait.ref.waitName)
            statement.executeUpdate()
        }
        // the record returned to the caller carries the unwrapped string
        return wait.copy(status = SignalWaitStatus.RESOLVED, resolvedPayload = payload?.let(::unwrapRawPayload))
    }

    private fun tryTimeoutWait(connection: Connection, wait: SignalWaitRecord, now: Instant): Boolean {
        if (wait.deadline == null) return false
        return connection.prepareStatement(TIMEOUT_WAIT_IF_DUE).use { statement ->
            statement.setString(1, wait.ref.workflowId.value)
            statement.setString(2, wait.ref.waitName)
            statement.setObject(3, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            statement.executeUpdate() == 1
        }
    }
}

private fun Connection.isTerminalWorkflow(workflowId: WorkflowId): Boolean =
    prepareStatement(SELECT_WORKFLOW_HEADER_STATUS).use { statement ->
        statement.setString(1, workflowId.value)
        statement.executeQuery().use { rows ->
            rows.next() && rows.getString("status") in TERMINAL_WORKFLOW_STATUSES
        }
    }

private fun Connection.findSignalIdByKey(write: SendSignalWrite): Long =
    prepareStatement(SELECT_SIGNAL_ID_BY_KEY).use { statement ->
        statement.setString(1, write.workflowId.value)
        statement.setString(2, write.signalName)
        statement.setString(3, write.idempotencyKey)
        statement.executeQuery().use { rows ->
            check(rows.next()) {
                "signal deduplication conflict for (${write.workflowId}, ${write.signalName}, ${write.idempotencyKey}) " +
                    "found no existing row"
            }
            rows.getLong("signal_id")
        }
    }

private fun ResultSet.toSignalRecord(): SignalRecord = SignalRecord(
    signalId = getLong("signal_id"),
    workflowId = WorkflowId(getString("workflow_id")),
    signalName = getString("signal_name"),
    idempotencyKey = getString("idempotency_key"),
    payload = getString("payload")?.let(::unwrapRawPayload), // callers read the exact string sent (issue #191)
    status = SignalRowCodec.parseSignalStatus(getString("status")),
    consumedByWait = getString("consumed_by_wait"),
)

/** Shared by the D17 machinery and the D24 snapshot's open-wait read (RunQueryRow.kt). */
internal fun ResultSet.toSignalWaitRecord(): SignalWaitRecord = SignalWaitRecord(
    ref = SignalWaitRef(WorkflowId(getString("workflow_id")), getString("wait_name")),
    signalName = getString("signal_name"),
    deadline = getObject("deadline", OffsetDateTime::class.java)?.toInstant(),
    status = SignalRowCodec.parseWaitStatus(getString("status")),
    resolvedPayload = getString("resolved_payload")?.let(::unwrapRawPayload), // callers read the exact string sent
)
