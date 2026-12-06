package dev.suspendo.postgres

import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.ResultSet
import javax.sql.DataSource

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

private val LOCK_WORKFLOW_STEP_LEASES = """
    SELECT COALESCE(lease_until > now(), false) AS live_lease
    FROM $TABLE_NAME
    WHERE workflow_id = ?
    FOR UPDATE
""".trimIndent()

private val LOCK_SIDE_EFFECT_STATUS = """
    SELECT status
    FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
    FOR UPDATE
""".trimIndent()

private val DELETE_UNKNOWN_SIDE_EFFECT = """
    DELETE FROM $SIDE_EFFECT_TABLE_NAME
    WHERE workflow_id = ? AND step_name = ? AND status = '${SideEffectStatus.INTENT_RECORDED.name}'
""".trimIndent()

/** Lease-guarded [SideEffectResolutionOps] delegate for [PostgresJournal] (D12). */
internal class PostgresSideEffectResolutionOps(
    private val dataSource: DataSource,
) : SideEffectResolutionOps {

    override suspend fun listUnknownSideEffects(): List<SideEffectRecord> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(LIST_UNKNOWN_SIDE_EFFECTS).use { statement ->
                statement.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.toSideEffectRow().toRecord()) }
                }
            }
        }
    }

    override suspend fun countUnknownSideEffects(): Int = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(COUNT_UNKNOWN_SIDE_EFFECTS).use { statement ->
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "count query on $SIDE_EFFECT_TABLE_NAME returned no row" }
                    rows.getInt("unknown_count")
                }
            }
        }
    }

    // resolveCompleted binds the payload's jsonb cast, so the lease-guarded
    // transition runs in the payload-retry transaction (issue #191); resolveFailed
    // and allowRetry bind no payload column and keep the plain transaction.
    override suspend fun resolveCompleted(ref: StepRef, payload: String?): SideEffectResolutionResult =
        transactionWithPayload(dataSource, payload) { connection, payload ->
            resolveGuarded(connection, ref) { updateSideEffectCompleted(connection, ref, payload) }
        }

    override suspend fun resolveFailed(ref: StepRef, message: String?): SideEffectResolutionResult =
        transaction(dataSource) { connection ->
            resolveGuarded(connection, ref) { updateSideEffectFailed(connection, ref, message) }
        }

    override suspend fun allowRetry(ref: StepRef): SideEffectResolutionResult =
        transaction(dataSource) { connection ->
            resolveGuarded(connection, ref) {
                connection.prepareStatement(DELETE_UNKNOWN_SIDE_EFFECT).use { statement ->
                    statement.setString(1, ref.workflowId.value)
                    statement.setString(2, ref.name)
                    statement.executeUpdate()
                }
            }
        }

    /** The lease-guarded verdict on the caller's transaction; [apply] applies the guarded transition. */
    private fun resolveGuarded(
        connection: Connection,
        ref: StepRef,
        apply: () -> Unit,
    ): SideEffectResolutionResult {
        val hasLiveLease = lockAndCheckLiveLease(connection, ref.workflowId.value)
        val status = lockAndReadStatus(connection, ref)
        return when {
            status == null -> SideEffectResolutionResult.NOT_FOUND
            status != SideEffectStatus.INTENT_RECORDED.name -> SideEffectResolutionResult.ALREADY_RESOLVED
            hasLiveLease -> SideEffectResolutionResult.LIVE_LEASE
            else -> {
                apply()
                SideEffectResolutionResult.RESOLVED
            }
        }
    }
}

private fun lockAndCheckLiveLease(connection: Connection, workflowId: String): Boolean =
    connection.prepareStatement(LOCK_WORKFLOW_STEP_LEASES).use { statement ->
        statement.setString(1, workflowId)
        statement.executeQuery().use { rows -> rows.hasAnyLiveLease() }
    }

private fun lockAndReadStatus(connection: Connection, ref: StepRef): String? =
    connection.prepareStatement(LOCK_SIDE_EFFECT_STATUS).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeQuery().use { rows -> if (rows.next()) rows.getString("status") else null }
    }

private fun ResultSet.hasAnyLiveLease(): Boolean {
    var live = false
    while (next()) {
        if (getBoolean("live_lease")) live = true
    }
    return live
}
