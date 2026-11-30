package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepStatus

/** Name of the journal table created by [JOURNAL_DDL_RESOURCE]. */
internal const val TABLE_NAME: String = "suspendo_step_journal"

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
