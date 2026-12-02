package dev.suspendo.sqlite

import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

/** Name of the side-effect journal table created by [JOURNAL_DDL_RESOURCE] (D12). */
internal const val SIDE_EFFECT_TABLE_NAME: String = "suspendo_side_effect_journal"

private val SELECT_SIDE_EFFECT = """
    SELECT workflow_id, step_name, idempotency_key, status, payload, error_message, created_at
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

private val INSERT_SIDE_EFFECT_INTENT = """
    INSERT INTO $SIDE_EFFECT_TABLE_NAME (workflow_id, step_name, idempotency_key, status, created_at, updated_at)
    VALUES (?, ?, ?, '${SideEffectStatus.INTENT_RECORDED.name}', ?, ?)
    ON CONFLICT (workflow_id, step_name) DO NOTHING
""".trimIndent()

private val COMPLETE_SIDE_EFFECT = """
    UPDATE $SIDE_EFFECT_TABLE_NAME
    SET status = '${SideEffectStatus.COMPLETED.name}', payload = ?,
        error_message = NULL, updated_at = ?
    WHERE workflow_id = ? AND step_name = ? AND status <> '${SideEffectStatus.COMPLETED.name}'
""".trimIndent()

private val FAIL_SIDE_EFFECT = """
    UPDATE $SIDE_EFFECT_TABLE_NAME
    SET status = '${SideEffectStatus.FAILED.name}', payload = NULL,
        error_message = ?, updated_at = ?
    WHERE workflow_id = ? AND step_name = ? AND status <> '${SideEffectStatus.COMPLETED.name}'
""".trimIndent()

/** One side-effect row mapped out of JDBC so status validation is unit-testable without a database. */
internal data class SideEffectRow(
    val workflowId: String,
    val stepName: String,
    val idempotencyKey: String,
    val status: String?,
    val payload: String?,
    val errorMessage: String?,
    val createdAt: Instant? = null,
) {
    internal fun toRecord(): SideEffectRecord {
        val parsedStatus = SideEffectStatus.entries.firstOrNull { it.name == status }
            ?: error("corrupt side-effect row: unknown status '$status'")
        return SideEffectRecord(
            ref = StepRef(WorkflowId(workflowId), stepName),
            idempotencyKey = idempotencyKey,
            status = parsedStatus,
            payload = payload,
            errorMessage = errorMessage,
            createdAt = createdAt,
        )
    }
}

internal fun readSideEffect(connection: Connection, ref: StepRef): SideEffectRecord? =
    connection.prepareStatement(SELECT_SIDE_EFFECT).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeQuery().use { rows ->
            if (rows.next()) rows.toSideEffectRow().toRecord() else null
        }
    }

internal fun Connection.registerSideEffectIntent(
    ref: StepRef,
    idempotencyKey: String,
    nowEpochMillis: Long,
): IntentRegistration {
    val created = prepareStatement(INSERT_SIDE_EFFECT_INTENT).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.setString(3, idempotencyKey)
        statement.setLong(4, nowEpochMillis)
        statement.setLong(5, nowEpochMillis)
        statement.executeUpdate() == 1
    }
    val record = checkNotNull(readSideEffect(this, ref)) {
        "side-effect row for $ref disappeared after intent registration"
    }
    return IntentRegistration(record = record, created = created)
}

internal fun Connection.updateSideEffectCompleted(
    ref: StepRef,
    payload: String?,
    nowEpochMillis: Long,
) {
    prepareStatement(COMPLETE_SIDE_EFFECT).use { statement ->
        statement.setString(1, payload)
        statement.setLong(2, nowEpochMillis)
        statement.setString(3, ref.workflowId.value)
        statement.setString(4, ref.name)
        statement.executeUpdate()
    }
}

internal fun Connection.updateSideEffectFailed(
    ref: StepRef,
    message: String?,
    nowEpochMillis: Long,
) {
    prepareStatement(FAIL_SIDE_EFFECT).use { statement ->
        statement.setString(1, message)
        statement.setLong(2, nowEpochMillis)
        statement.setString(3, ref.workflowId.value)
        statement.setString(4, ref.name)
        statement.executeUpdate()
    }
}

internal fun ResultSet.toSideEffectRow(): SideEffectRow = SideEffectRow(
    workflowId = getString("workflow_id"),
    stepName = getString("step_name"),
    idempotencyKey = getString("idempotency_key"),
    status = getString("status"),
    payload = getString("payload"),
    errorMessage = getString("error_message"),
    createdAt = Instant.ofEpochMilli(getLong("created_at")),
)
