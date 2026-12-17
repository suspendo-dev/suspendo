package dev.suspendo.postgres

import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime

// The D24 snapshot's reads: primary-key-prefix scans over the existing tables,
// no LIMIT — a run cannot hold more step/timer/wait rows than the distinct
// names its body declared (name-keyed primary keys), so the listing is bounded
// by construction; the #136 backend-LIMIT rule stays reserved for cross-run
// listings. Plain SELECTs, one statement per table, auto-commit: the snapshot
// answers exactly what the journal answers at read time (a prune committing
// mid-snapshot surfaces as a partial view), and nothing is touched — no
// guarded touch, which would reset the retention clock (D20 cost (b)).

private val SELECT_RUN_HEADER = """
    SELECT status, updated_at, fence FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?
""".trimIndent()

private val SELECT_RUN_STEPS = """
    SELECT step_name, status, attempt, error_message, retryable, schema_hash, updated_at
    FROM $TABLE_NAME WHERE workflow_id = ? ORDER BY step_name ASC
""".trimIndent()

private val SELECT_RUN_PENDING_TIMERS = """
    SELECT timer_name, due_at FROM $TIMER_TABLE_NAME
    WHERE workflow_id = ? AND status = '${TimerStatus.SCHEDULED.name}'
    ORDER BY timer_name ASC
""".trimIndent()

private val SELECT_RUN_OPEN_WAITS = """
    SELECT workflow_id, wait_name, signal_name, deadline, status, resolved_payload
    FROM $SIGNAL_WAITS_TABLE_NAME WHERE workflow_id = ? AND status = '${SignalWaitStatus.WAITING.name}'
    ORDER BY wait_name ASC
""".trimIndent()

/** SQL read helpers for [PostgresJournal]'s [dev.suspendo.core.RunQuery] capability (design notes, D24) — pure reads. */
internal object PostgresRunQueryStore {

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
                buildList { while (rows.next()) add(rows.toPendingTimerRecord(workflowId)) }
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
    updatedAt = getObject("updated_at", OffsetDateTime::class.java).toInstant(),
    fence = getLong("fence"),
)

private fun ResultSet.toRunStepRow(): RunStepRow = RunStepRow(
    name = getString("step_name"),
    status = parseStepStatus(getString("status")),
    attempt = getInt("attempt"),
    retryable = getObject("retryable") as Boolean?,
    errorMessage = getString("error_message"),
    schemaHash = getString("schema_hash"),
    updatedAt = getObject("updated_at", OffsetDateTime::class.java).toInstant(),
)

// The WHERE clause already filtered to SCHEDULED; the status is named by the filter, not the row.
private fun ResultSet.toPendingTimerRecord(workflowId: WorkflowId): TimerRecord = TimerRecord(
    ref = TimerRef(workflowId, getString("timer_name")),
    dueAt = getObject("due_at", OffsetDateTime::class.java).toInstant(),
    status = TimerStatus.SCHEDULED,
)

/** Corrupt-row guard shared by the snapshot's status columns (mirrors JournalRow.toOutcome). */
private fun parseStepStatus(raw: String?): StepStatus =
    StepStatus.entries.firstOrNull { it.name == raw }
        ?: error("corrupt journal row: unknown status '$raw'")
