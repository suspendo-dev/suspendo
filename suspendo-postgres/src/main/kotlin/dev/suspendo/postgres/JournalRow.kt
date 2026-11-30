package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.OffsetDateTime

/** Name of the journal table created by [JOURNAL_DDL_RESOURCE]. */
internal const val TABLE_NAME: String = "suspendo_step_journal"

private val SELECT_OUTCOME = """
    SELECT status, payload, error_message, retryable, attempt
    FROM $TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

/**
 * One row of the step journal mapped positionally out of JDBC, so the protocol
 * mapping in [toOutcome] is unit-testable without a database.
 */
internal data class JournalRow(
    val status: String?,
    val payload: String?,
    val errorMessage: String?,
    val retryable: Boolean?,
    val attempt: Int = 1,
) {
    /**
     * Maps the stored row to the core protocol outcome. A RUNNING row has no
     * outcome yet; an unknown status means the row was written by something
     * other than this journal and fails loudly (corrupt-journal guard).
     */
    internal fun toOutcome(): StepOutcome? = when (status) {
        StepStatus.COMPLETED.name -> StepOutcome.Completed(payload)
        StepStatus.FAILED.name -> StepOutcome.Failed(errorMessage, retryable == true, attempt)
        StepStatus.RUNNING.name -> null
        else -> error("corrupt journal row: unknown status '$status'")
    }
}

/** Reads the journal row for [ref], or `null` when no row is recorded. */
internal fun readOutcome(connection: Connection, ref: StepRef): JournalRow? =
    connection.prepareStatement(SELECT_OUTCOME).use { statement ->
        statement.setString(1, ref.workflowId.value)
        statement.setString(2, ref.name)
        statement.executeQuery().use { rows ->
            if (rows.next()) rows.toJournalRow() else null
        }
    }

internal fun ResultSet.toJournalRow(): JournalRow = JournalRow(
    status = getString("status"),
    payload = getString("payload"),
    errorMessage = getString("error_message"),
    retryable = getObject("retryable") as Boolean?,
    attempt = getInt("attempt"),
)

internal fun ResultSet.toClaimedRun(): ClaimedRun = ClaimedRun(
    workflowId = WorkflowId(getString("workflow_id")),
    stepName = getString("step_name"),
    attempt = getInt("attempt"),
    leasedBy = WorkerId(getString("leased_by")),
    leaseUntil = getObject("lease_until", OffsetDateTime::class.java).toInstant(),
)
