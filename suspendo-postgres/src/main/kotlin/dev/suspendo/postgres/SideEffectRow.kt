package dev.suspendo.postgres

import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime

/** Name of the side-effect journal table created by [SIDE_EFFECT_JOURNAL_DDL_RESOURCE] (D12). */
internal const val SIDE_EFFECT_TABLE_NAME: String = "suspendo_side_effect_journal"

private val SELECT_SIDE_EFFECT = """
    SELECT workflow_id, step_name, idempotency_key, status, payload, error_message, created_at
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

private val INSERT_SIDE_EFFECT_INTENT = """
    INSERT INTO $SIDE_EFFECT_TABLE_NAME (workflow_id, step_name, idempotency_key, status, created_at, updated_at)
    VALUES (?, ?, ?, '${SideEffectStatus.INTENT_RECORDED.name}', now(), now())
    ON CONFLICT (workflow_id, step_name) DO NOTHING
""".trimIndent()

private val COMPLETE_SIDE_EFFECT = """
    UPDATE $SIDE_EFFECT_TABLE_NAME
    SET status = '${SideEffectStatus.COMPLETED.name}', payload = CAST(? AS jsonb),
        error_message = NULL, updated_at = now()
    WHERE workflow_id = ? AND step_name = ? AND status <> '${SideEffectStatus.COMPLETED.name}'
""".trimIndent()

private val FAIL_SIDE_EFFECT = """
    UPDATE $SIDE_EFFECT_TABLE_NAME
    SET status = '${SideEffectStatus.FAILED.name}', payload = NULL,
        error_message = ?, updated_at = now()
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

internal fun registerSideEffectIntent(
    connection: Connection,
    ref: StepRef,
    idempotencyKey: String,
): IntentRegistration {
    val created = connection.prepareStatement(INSERT_SIDE_EFFECT_INTENT).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.setString(3, idempotencyKey)
        statement.executeUpdate() == 1
    }
    val record = checkNotNull(readSideEffect(connection, ref)) {
        "side-effect row for $ref disappeared after intent registration"
    }
    return IntentRegistration(record = record, created = created)
}

internal fun updateSideEffectCompleted(connection: Connection, ref: StepRef, payload: String?) {
    connection.prepareStatement(COMPLETE_SIDE_EFFECT).use { statement ->
        statement.setString(1, payload)
        statement.setString(2, ref.workflowId.value)
        statement.setString(3, ref.name)
        statement.executeUpdate()
    }
}

internal fun updateSideEffectFailed(connection: Connection, ref: StepRef, message: String?) {
    connection.prepareStatement(FAIL_SIDE_EFFECT).use { statement ->
        statement.setString(1, message)
        statement.setString(2, ref.workflowId.value)
        statement.setString(3, ref.name)
        statement.executeUpdate()
    }
}

internal fun ResultSet.toSideEffectRow(): SideEffectRow = SideEffectRow(
    workflowId = getString("workflow_id"),
    stepName = getString("step_name"),
    idempotencyKey = getString("idempotency_key"),
    status = getString("status"),
    payload = getString("payload")?.let(::unwrapRawPayload), // callers read the exact string resolved (issue #191)
    errorMessage = getString("error_message"),
    createdAt = getObject("created_at", OffsetDateTime::class.java)?.toInstant(),
)
