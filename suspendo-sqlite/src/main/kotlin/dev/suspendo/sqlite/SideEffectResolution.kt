package dev.suspendo.sqlite

import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import java.sql.Connection

private val LIST_UNKNOWN_SIDE_EFFECTS = """
    SELECT workflow_id, step_name, idempotency_key, status, payload, error_message, created_at
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE status = '${SideEffectStatus.INTENT_RECORDED.name}'
    ORDER BY updated_at ASC, workflow_id ASC, step_name ASC
""".trimIndent()

private val COUNT_UNKNOWN_SIDE_EFFECTS = """
    SELECT count(*) AS unknown_count
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE status = '${SideEffectStatus.INTENT_RECORDED.name}'
""".trimIndent()

private val CHECK_LIVE_WORKFLOW_LEASE = """
    SELECT 1
    FROM $TABLE_NAME
    WHERE workflow_id = ? AND lease_until > ?
    LIMIT 1
""".trimIndent()

private val SELECT_SIDE_EFFECT_STATUS = """
    SELECT status
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

private val DELETE_UNKNOWN_SIDE_EFFECT = """
    DELETE FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ? AND status = '${SideEffectStatus.INTENT_RECORDED.name}'
""".trimIndent()

internal fun Connection.listUnknownSideEffects(): List<SideEffectRecord> =
    prepareStatement(LIST_UNKNOWN_SIDE_EFFECTS).use { statement ->
        statement.executeQuery().use { rows ->
            buildList { while (rows.next()) add(rows.toSideEffectRow().toRecord()) }
        }
    }

internal fun Connection.countUnknownSideEffects(): Int =
    prepareStatement(COUNT_UNKNOWN_SIDE_EFFECTS).use { statement ->
        statement.executeQuery().use { rows ->
            check(rows.next()) { "count query on $SIDE_EFFECT_TABLE_NAME returned no row" }
            rows.getInt("unknown_count")
        }
    }

internal fun Connection.resolveSideEffectCompleted(
    ref: StepRef,
    payload: String?,
    nowEpochMillis: Long,
): SideEffectResolutionResult = resolveGuarded(ref, nowEpochMillis) {
    updateSideEffectCompleted(ref, payload, nowEpochMillis)
}

internal fun Connection.resolveSideEffectFailed(
    ref: StepRef,
    message: String?,
    nowEpochMillis: Long,
): SideEffectResolutionResult = resolveGuarded(ref, nowEpochMillis) {
    updateSideEffectFailed(ref, message, nowEpochMillis)
}

internal fun Connection.allowSideEffectRetry(
    ref: StepRef,
    nowEpochMillis: Long,
): SideEffectResolutionResult = resolveGuarded(ref, nowEpochMillis) {
    prepareStatement(DELETE_UNKNOWN_SIDE_EFFECT).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeUpdate()
    }
}

private fun Connection.resolveGuarded(
    ref: StepRef,
    nowEpochMillis: Long,
    apply: () -> Unit,
): SideEffectResolutionResult {
    val status = readSideEffectStatus(ref)
    val liveLease = hasLiveWorkflowLease(ref.workflowId.value, nowEpochMillis)
    return when {
        status == null -> SideEffectResolutionResult.NOT_FOUND
        status != SideEffectStatus.INTENT_RECORDED.name -> SideEffectResolutionResult.ALREADY_RESOLVED
        liveLease -> SideEffectResolutionResult.LIVE_LEASE
        else -> {
            apply()
            SideEffectResolutionResult.RESOLVED
        }
    }
}

private fun Connection.hasLiveWorkflowLease(workflowId: String, nowEpochMillis: Long): Boolean =
    prepareStatement(CHECK_LIVE_WORKFLOW_LEASE).use { statement ->
        statement.setString(1, workflowId)
        statement.setLong(2, nowEpochMillis)
        statement.executeQuery().use { rows -> rows.next() }
    }

private fun Connection.readSideEffectStatus(ref: StepRef): String? =
    prepareStatement(SELECT_SIDE_EFFECT_STATUS).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeQuery().use { rows -> if (rows.next()) rows.getString("status") else null }
    }
