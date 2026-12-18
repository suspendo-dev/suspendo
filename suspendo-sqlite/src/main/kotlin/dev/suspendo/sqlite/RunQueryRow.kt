package dev.suspendo.sqlite

import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.RunSummary
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

// The D24 snapshot's reads: primary-key-prefix scans over the existing tables,
// no LIMIT — a run cannot hold more step/timer/wait rows than the distinct
// names its body declared (name-keyed primary keys), so the listing is bounded
// by construction; the #136 backend-LIMIT rule stays reserved for cross-run
// listings. Plain SELECTs inside the journal's `read{}` transaction (the
// embedded analogue of one consistent read view), and nothing is touched — no
// guarded touch, which would reset the retention clock (D20 cost (b)).

private val SELECT_RUN_HEADER = "SELECT status, updated_at, fence FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val SELECT_RUN_STEPS = """
    SELECT step_name, status, attempt, error_message, retryable, $SCHEMA_HASH_COLUMN, updated_at
    FROM $TABLE_NAME WHERE workflow_id = ? ORDER BY step_name ASC
""".trimIndent()

private val SELECT_RUN_PENDING_TIMERS = """
    SELECT workflow_id, timer_name, due_at, status FROM $TIMER_TABLE_NAME
    WHERE workflow_id = ? AND status = 'SCHEDULED'
    ORDER BY timer_name ASC
""".trimIndent()

private val SELECT_RUN_OPEN_WAITS = """
    SELECT workflow_id, wait_name, signal_name, deadline, status, resolved_payload
    FROM $SIGNAL_WAITS_TABLE_NAME WHERE workflow_id = ? AND status = 'WAITING'
    ORDER BY wait_name ASC
""".trimIndent()

/** SQL read helpers for [SqliteJournal]'s [dev.suspendo.core.RunQuery] capability (design notes, D24) — pure reads. */
internal object SqliteRunQueryStore {

    /** Assembles [workflowId]'s snapshot from four per-table PK-prefix reads; `null` when nothing exists. */
    internal fun queryRun(connection: Connection, workflowId: WorkflowId): RunSnapshot? {
        val header = readHeader(connection, workflowId)
        val steps = readSteps(connection, workflowId)
        val pendingTimers = readPendingTimers(connection, workflowId)
        val openWaits = readOpenWaits(connection, workflowId)
        val started = header != null || steps.isNotEmpty() || pendingTimers.isNotEmpty() || openWaits.isNotEmpty()
        return if (!started) null else RunSnapshot(workflowId, header, steps, pendingTimers, openWaits)
    }

    private fun readHeader(connection: Connection, workflowId: WorkflowId): RunSnapshotHeader? =
        connection.prepareStatement(SELECT_RUN_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows -> if (rows.next()) rows.toRunSnapshotHeader() else null }
        }

    private fun readSteps(connection: Connection, workflowId: WorkflowId): List<RunStepRow> =
        connection.prepareStatement(SELECT_RUN_STEPS).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toRunStepRow()) }
            }
        }

    private fun readPendingTimers(connection: Connection, workflowId: WorkflowId): List<TimerRecord> =
        connection.prepareStatement(SELECT_RUN_PENDING_TIMERS).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toTimerRecord()) }
            }
        }

    private fun readOpenWaits(connection: Connection, workflowId: WorkflowId): List<SignalWaitRecord> =
        connection.prepareStatement(SELECT_RUN_OPEN_WAITS).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toSignalWaitRecord()) }
            }
        }
}

private fun ResultSet.toRunSnapshotHeader(): RunSnapshotHeader = RunSnapshotHeader(
    status = parseStepStatus(getString("status")),
    updatedAt = Instant.ofEpochMilli(getLong("updated_at")),
    fence = getLong("fence"),
)

private fun ResultSet.toRunStepRow(): RunStepRow = RunStepRow(
    name = getString("step_name"),
    status = parseStepStatus(getString("status")),
    attempt = getInt("attempt"),
    retryable = booleanOrNull("retryable"),
    errorMessage = getString("error_message"),
    schemaHash = getString(SCHEMA_HASH_COLUMN),
    updatedAt = Instant.ofEpochMilli(getLong("updated_at")),
)

/**
 * One grouped listing row ([RUN_LISTING] and its issue-#287 filter variants)
 * as a [RunSummary]: statuses without rows are absent (the pivoted counts
 * come back 0 and are dropped), mirroring the [StepStatusCounts] convention;
 * the lease pair is null when no unexpired lease surfaced (`max` over an
 * empty `FILTER` arm is NULL — the SQLite analogue of the Postgres listing's
 * `now()` filter).
 */
internal fun ResultSet.toRunSummary(): RunSummary = RunSummary(
    workflowId = WorkflowId(getString("workflow_id")),
    statusCounts = buildMap {
        getInt("running_count").takeIf { it > 0 }?.let { put(StepStatus.RUNNING, it) }
        getInt("completed_count").takeIf { it > 0 }?.let { put(StepStatus.COMPLETED, it) }
        getInt("failed_count").takeIf { it > 0 }?.let { put(StepStatus.FAILED, it) }
    },
    lastActivityAt = Instant.ofEpochMilli(getLong("last_activity_at")),
    leasedBy = getString("leased_by"),
    leaseUntil = (getObject("lease_until") as Number?)?.toLong()?.let(Instant::ofEpochMilli),
)

/** Corrupt-row guard shared by the snapshot's status columns (mirrors JournalRow.toOutcome). */
private fun parseStepStatus(raw: String?): StepStatus =
    StepStatus.entries.firstOrNull { it.name == raw }
        ?: error("corrupt journal row: unknown status '$raw'")
