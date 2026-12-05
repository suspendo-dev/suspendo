package dev.suspendo.postgres

import dev.suspendo.core.PruneResult
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import java.time.Duration
import javax.sql.DataSource

private val TERMINAL_STATUSES_SQL = "('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')"

/**
 * The bounded candidate scan (design notes, D20): oldest terminal header write
 * first — the header's `updated_at` is the last verdict write and the
 * retention age — computed against Postgres `now()` only (the D4/D5
 * database-clock contract; the application never passes an instant). A plain
 * read on purpose: taking row locks here (before the children) would invert
 * the retry's child-locks-before-header-lock order and could deadlock.
 * Overlapping concurrent prunes converge on the per-run re-check instead.
 */
private val SELECT_PRUNABLE_CANDIDATES = """
    SELECT workflow_id
    FROM $WORKFLOW_TABLE_NAME
    WHERE status IN $TERMINAL_STATUSES_SQL AND updated_at <= now() - (? * interval '1 millisecond')
    ORDER BY updated_at ASC, workflow_id ASC
    LIMIT ?
""".trimIndent()

private val COUNT_PRUNABLE_RUNS = """
    SELECT count(*) AS prunable
    FROM $WORKFLOW_TABLE_NAME
    WHERE status IN $TERMINAL_STATUSES_SQL AND updated_at <= now() - (? * interval '1 millisecond')
""".trimIndent()

/**
 * Children first (design notes, D20): the deletes take the run's child row
 * locks — blocking behind a concurrent `AdminWriteOps.retry`'s `FOR UPDATE`
 * step-row locks — before the header is re-read. The side-effect delete
 * carries the per-row status filter: `INTENT_RECORDED` rows are evidence
 * awaiting resolution (D12) and are never pruned, even for a terminal run.
 */
private val DELETE_RUN_STEPS = "DELETE FROM $TABLE_NAME WHERE workflow_id = ?"

private val DELETE_RUN_TIMERS = "DELETE FROM $TIMER_TABLE_NAME WHERE workflow_id = ?"

private val DELETE_RUN_SIGNALS = "DELETE FROM $SIGNALS_TABLE_NAME WHERE workflow_id = ?"

private val DELETE_RUN_SIGNAL_WAITS = "DELETE FROM $SIGNAL_WAITS_TABLE_NAME WHERE workflow_id = ?"

private val DELETE_RUN_RESOLVED_SIDE_EFFECTS =
    "DELETE FROM $SIDE_EFFECT_TABLE_NAME WHERE workflow_id = ? AND status <> 'INTENT_RECORDED'"

private val DELETE_RUN_QUEUE_ITEMS = "DELETE FROM $QUEUE_ITEMS_TABLE_NAME WHERE workflow_id = ?"

/**
 * Outbound events are run history too (D21): one delete line — no status filter,
 * an event has no lifecycle to filter on — served by the table's PK, whose
 * `workflow_id` prefix makes it the retention-delete index (no V8-style companion).
 */
private val DELETE_RUN_EVENTS = "DELETE FROM $WORKFLOW_EVENTS_TABLE_NAME WHERE workflow_id = ?"

/**
 * The header re-check (design notes, D20, the retry-vs-prune guard): inside
 * the same transaction that deleted the children, re-read the header under
 * `FOR UPDATE` — after the retry's own child-locks-before-header-lock order —
 * and keep it only if it is still terminal **and** still past the cutoff (a
 * concurrent retry or kill rewrites `updated_at = now()`, freshening the age).
 */
private val RECHECK_RUN_HEADER = """
    SELECT workflow_id FROM $WORKFLOW_TABLE_NAME
    WHERE workflow_id = ? AND status IN $TERMINAL_STATUSES_SQL
      AND updated_at <= now() - (? * interval '1 millisecond')
    FOR UPDATE
""".trimIndent()

/** Header last: the only row whose existence defines the run is never outlived by its children. */
private val DELETE_RUN_HEADER = "DELETE FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

/**
 * Transactional SQL operations backing [PostgresJournal]'s
 * [dev.suspendo.core.RetentionOps] capability (design notes, D20).
 */
internal object PostgresRetentionStore {

    /** The cheap dry run: how many runs [prune] could remove right now, judged by Postgres `now()`. */
    fun countPrunable(connection: Connection, retention: Duration): Int =
        connection.prepareStatement(COUNT_PRUNABLE_RUNS).use { statement ->
            statement.setLong(1, retention.toMillis())
            statement.executeQuery().use { rows -> if (rows.next()) rows.getInt("prunable") else 0 }
        }

    /** The bounded, deterministic candidate list: oldest terminal header write first (D20). */
    fun selectPrunableCandidates(connection: Connection, retention: Duration, limit: Int): List<WorkflowId> =
        connection.prepareStatement(SELECT_PRUNABLE_CANDIDATES).use { statement ->
            statement.setLong(1, retention.toMillis())
            statement.setInt(2, limit)
            statement.executeQuery().use { rows ->
                buildList {
                    while (rows.next()) add(WorkflowId(rows.getString("workflow_id")))
                }
            }
        }

    /**
     * Prunes one run inside the caller's transaction: children first, guarded
     * header re-check, header last. Returns the honest per-table counts of the
     * rows this transaction deleted, or `null` when the header re-check lost
     * the retry-vs-prune race and the caller must roll the run's deletes back.
     */
    fun pruneRun(connection: Connection, workflowId: WorkflowId, retention: Duration): RunPruneCounts? {
        val counts = deleteChildren(connection, workflowId)
        // Retry-vs-prune re-check (D20): no row under FOR UPDATE means a concurrent
        // retry won (header now RUNNING) or another pruner removed it — abort, and
        // the whole run's transaction rolls back with the children restored.
        val stillPrunable = connection.prepareStatement(RECHECK_RUN_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setLong(2, retention.toMillis())
            statement.executeQuery().use { rows -> rows.next() }
        }
        if (!stillPrunable) return null
        val headerDeleted = connection.prepareStatement(DELETE_RUN_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeUpdate()
        }
        check(headerDeleted == 1) { "run header for ${workflowId.value} vanished under its own FOR UPDATE lock" }
        return counts
    }

    /** Deletes the run's children in D20 order, returning their honest `executeUpdate` counts. */
    private fun deleteChildren(connection: Connection, workflowId: WorkflowId): RunPruneCounts = RunPruneCounts(
        stepsDeleted = executeDelete(connection, DELETE_RUN_STEPS, workflowId),
        timersDeleted = executeDelete(connection, DELETE_RUN_TIMERS, workflowId),
        signalsDeleted = executeDelete(connection, DELETE_RUN_SIGNALS, workflowId),
        signalWaitsDeleted = executeDelete(connection, DELETE_RUN_SIGNAL_WAITS, workflowId),
        sideEffectsDeleted = executeDelete(connection, DELETE_RUN_RESOLVED_SIDE_EFFECTS, workflowId),
        queueItemsDeleted = executeDelete(connection, DELETE_RUN_QUEUE_ITEMS, workflowId),
        eventsDeleted = executeDelete(connection, DELETE_RUN_EVENTS, workflowId),
    )

    /** Runs one guarded child delete, returning its honest row count. */
    private fun executeDelete(connection: Connection, sql: String, workflowId: WorkflowId): Int =
        connection.prepareStatement(sql).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeUpdate()
        }
}

/**
 * Honest per-table counts of one committed per-run prune transaction — folded
 * across a batch into the public [PruneResult], so a rolled-back run (whose
 * counts never materialize) contributes nothing.
 */
internal data class RunPruneCounts(
    val stepsDeleted: Int,
    val timersDeleted: Int,
    val signalsDeleted: Int,
    val signalWaitsDeleted: Int,
    val sideEffectsDeleted: Int,
    val queueItemsDeleted: Int,
    val eventsDeleted: Int,
)

/**
 * Runs [block] as one database transaction whose commit the block itself
 * decides (design notes, D20): a non-null return commits — the header was
 * deleted under its `FOR UPDATE` lock — while a `null` return rolls the
 * transaction back without an exception, restoring the already-deleted
 * children exactly as a crash mid-prune would (the retry-vs-prune loser's
 * path). Returns [block]'s result; a failing transaction rolls back and
 * rethrows. JDBC is blocking, hence Dispatchers.IO.
 *
 * Deliberately not instantiated with `T = Boolean`: a `false` verdict must be
 * distinguishable from the abort signal, which is exactly the bug the
 * retry-vs-prune race test caught in the first draft (a `false` result took
 * the non-null commit branch and orphaned the run's children).
 */
internal suspend fun <T> abortableTransaction(dataSource: DataSource, block: (Connection) -> T?): T? =
    withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val result = block(connection)
                if (result != null) connection.commit() else connection.rollback()
                result
            } catch (failure: SQLException) {
                rollbackAndRethrow(connection, failure)
            }
        }
    }
