package dev.suspendo.sqlite

import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection

private val TERMINAL_STATUSES_SQL = "('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')"

/**
 * The bounded candidate scan (design notes, D20): oldest terminal header write
 * first — the header's `updated_at` is the last verdict write and the
 * retention age. SQLite has no database clock (D20 "Who judges time", the
 * documented embedded divergence from PostgresJournal's `now()`): the cutoff
 * epoch millis come from the journal's injected [dev.suspendo.core.Clock] and
 * are bound as a plain parameter. A plain read on purpose, exactly like the
 * Postgres scan: no locks here before the children, so the per-run re-check
 * remains the only guard.
 */
private val SELECT_PRUNABLE_CANDIDATES = """
    SELECT workflow_id
    FROM $WORKFLOW_TABLE_NAME
    WHERE status IN $TERMINAL_STATUSES_SQL AND updated_at <= ?
    ORDER BY updated_at ASC, workflow_id ASC
    LIMIT ?
""".trimIndent()

private val COUNT_PRUNABLE_RUNS = """
    SELECT count(*) AS prunable
    FROM $WORKFLOW_TABLE_NAME
    WHERE status IN $TERMINAL_STATUSES_SQL AND updated_at <= ?
""".trimIndent()

/**
 * Children first (design notes, D20), one `BEGIN IMMEDIATE` transaction per
 * run. The side-effect delete carries the per-row status filter:
 * `INTENT_RECORDED` rows are evidence awaiting resolution (D12) and are never
 * pruned, even for a terminal run. `suspendo_schedules` is never touched —
 * schedules are configuration, not run history.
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
 * an event has no lifecycle to filter on — served by the table's primary key,
 * whose `workflow_id` prefix makes it the retention-delete index (no V8-style
 * companion index).
 */
private val DELETE_RUN_EVENTS = "DELETE FROM $WORKFLOW_EVENTS_TABLE_NAME WHERE workflow_id = ?"

/**
 * The header re-check (design notes, D20, the retry-vs-prune guard): inside
 * the same transaction that deleted the children, re-read the header and keep
 * it only if it is still terminal **and** still past the cutoff. On SQLite
 * there is no `FOR UPDATE` — `BEGIN IMMEDIATE`'s single-writer rule already
 * serializes every transaction on the database — but the guard itself is kept
 * unchanged, so the contract (a run whose header stopped being terminal or
 * past the cutoff mid-prune rolls the whole run back) holds by the same
 * statement order as Postgres, and a future change to SQLite's concurrency
 * (e.g. a WAL multi-writer mode or a pooled-connection journal) cannot
 * silently drop it.
 */
private val RECHECK_RUN_HEADER = """
    SELECT workflow_id FROM $WORKFLOW_TABLE_NAME
    WHERE workflow_id = ? AND status IN $TERMINAL_STATUSES_SQL
      AND updated_at <= ?
""".trimIndent()

/** Header last: the only row whose existence defines the run is never outlived by its children. */
private val DELETE_RUN_HEADER = "DELETE FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

/**
 * The shared retention contract's aging seam: rewrites one run header's
 * `updated_at` to an epoch-millis instant the caller computes from the
 * journal's own injected clock (the in-SQL analogue of the Postgres spec's
 * `updated_at = now() - olderThan`).
 */
internal const val AGE_WORKFLOW_HEADER_SQL =
    "UPDATE $WORKFLOW_TABLE_NAME SET updated_at = ? WHERE workflow_id = ?"

/**
 * The shared run-fence contract's bump seam (issue #223): advances one run
 * header's monotone `fence` — the in-SQL analogue of one admin write's bump
 * (the Postgres upsert's conflict arm).
 */
internal const val BUMP_WORKFLOW_FENCE_SQL =
    "UPDATE $WORKFLOW_TABLE_NAME SET fence = fence + ? WHERE workflow_id = ?"

/**
 * The shared queue lifecycle contract's reopen seam (issue #242): flips one
 * run header back to `RUNNING` — the in-SQL analogue of `AdminWriteOps.retry`'s
 * header reopen (SQLite carries no admin surface, so the contract drives the
 * reopen through this seam; the fence is untouched, mirroring the in-memory
 * seam).
 */
internal const val REOPEN_WORKFLOW_HEADER_SQL =
    "UPDATE $WORKFLOW_TABLE_NAME SET status = ?, updated_at = ? WHERE workflow_id = ?"

/**
 * Transactional SQL operations backing [SqliteJournal]'s
 * [dev.suspendo.core.RetentionOps] capability (design notes, D20) — the same
 * statement order and guards as `PostgresRetentionStore`, with the cutoff
 * judged by the journal's injected clock instead of Postgres `now()`.
 */
internal object SqliteRetentionStore {

    /** The cheap dry run: how many runs [prune] could remove right now. */
    fun countPrunable(connection: Connection, cutoffEpochMillis: Long): Int =
        connection.prepareStatement(COUNT_PRUNABLE_RUNS).use { statement ->
            statement.setLong(1, cutoffEpochMillis)
            statement.executeQuery().use { rows -> if (rows.next()) rows.getInt("prunable") else 0 }
        }

    /** The bounded, deterministic candidate list: oldest terminal header write first (D20). */
    fun selectPrunableCandidates(connection: Connection, cutoffEpochMillis: Long, limit: Int): List<WorkflowId> =
        connection.prepareStatement(SELECT_PRUNABLE_CANDIDATES).use { statement ->
            statement.setLong(1, cutoffEpochMillis)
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
     * (the header is no longer terminal or no longer past the cutoff — the
     * retry-vs-prune analogue) and the caller must roll the run's deletes back.
     */
    fun pruneRun(connection: Connection, workflowId: WorkflowId, cutoffEpochMillis: Long): SqliteRunPruneCounts? {
        val counts = deleteChildren(connection, workflowId)
        // Retry-vs-prune re-check (D20): no row means the header went
        // non-terminal or moved past the cutoff (or another pruner removed it)
        // — abort, and the whole run's transaction rolls back with the
        // children restored.
        val stillPrunable = connection.prepareStatement(RECHECK_RUN_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setLong(2, cutoffEpochMillis)
            statement.executeQuery().use { rows -> rows.next() }
        }
        if (!stillPrunable) return null
        val headerDeleted = connection.prepareStatement(DELETE_RUN_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeUpdate()
        }
        check(headerDeleted == 1) { "run header for ${workflowId.value} vanished between its re-check and delete" }
        return counts
    }

    /** Deletes the run's children in D20 order, returning their honest row counts. */
    private fun deleteChildren(connection: Connection, workflowId: WorkflowId): SqliteRunPruneCounts = SqliteRunPruneCounts(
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
 * across a batch into the public [dev.suspendo.core.PruneResult], so a
 * rolled-back run (whose counts never materialize) contributes nothing.
 */
internal data class SqliteRunPruneCounts(
    val stepsDeleted: Int,
    val timersDeleted: Int,
    val signalsDeleted: Int,
    val signalWaitsDeleted: Int,
    val sideEffectsDeleted: Int,
    val queueItemsDeleted: Int,
    val eventsDeleted: Int,
)
