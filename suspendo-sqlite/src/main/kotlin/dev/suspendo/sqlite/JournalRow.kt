package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

/** Name of the step journal table created by [JOURNAL_DDL_RESOURCE]. */
internal const val TABLE_NAME: String = "suspendo_step_journal"

/** Name of the timer journal table created by [JOURNAL_DDL_RESOURCE]. */
internal const val TIMER_TABLE_NAME: String = "suspendo_timer_journal"

/** The nullable per-step schema hash column (D10 v2, issue #267) on the step journal table. */
internal const val SCHEMA_HASH_COLUMN: String = "schema_hash"

private val SELECT_OUTCOME = """
    SELECT status, payload, error_message, retryable, attempt, $SCHEMA_HASH_COLUMN
    FROM $TABLE_NAME
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

/**
 * One row of the step journal mapped positionally out of JDBC, so the protocol
 * mapping in [toOutcome] is unit-testable without a database. SQLite has no
 * native BOOLEAN or instant types: `retryable` is INTEGER 0/1/NULL, and every
 * timestamp is INTEGER epoch milliseconds written from the journal's
 * [dev.suspendo.core.Clock].
 */
internal data class JournalRow(
    val status: String?,
    val payload: String?,
    val errorMessage: String?,
    val retryable: Boolean?,
    val attempt: Int = 1,
    val schemaHash: String? = null,
) {
    /**
     * Maps the stored row to the core protocol outcome. A RUNNING row has no
     * outcome yet; an unknown status means the row was written by something
     * other than this journal and fails loudly (corrupt-journal guard). A NULL
     * `schema_hash` is a pre-D10-v2 row: the completion carries no schema identity.
     */
    internal fun toOutcome(): StepOutcome? = when (status) {
        StepStatus.COMPLETED.name -> StepOutcome.Completed(payload, schemaHash)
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

/** JDBC reader for a nullable boolean stored as INTEGER 0/1 (`null` when SQL NULL). */
internal fun ResultSet.booleanOrNull(column: String): Boolean? {
    val value = getInt(column)
    return if (wasNull()) null else value == 1
}

/**
 * In-place upgrade of `suspendo_step_journal` for the per-step schema hash
 * (D10 v2, issue #267): a pre-upgrade table gains the nullable
 * [SCHEMA_HASH_COLUMN] via `ALTER TABLE ADD COLUMN` — the D19/D22 pattern,
 * no rebuild. Existing rows keep NULL (a pre-guardrail completion never gains
 * a hash); fresh databases are created at the final shape by the resource DDL
 * and skip the upgrade. Idempotent: the column is added only when the table
 * exists and lacks it.
 */
internal fun migrateStepJournalToSchemaHash(connection: Connection) {
    val columns = connection.createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($TABLE_NAME)").use { rows ->
            buildList {
                while (rows.next()) add(rows.getString("name"))
            }
        }
    }
    if (columns.isEmpty() || SCHEMA_HASH_COLUMN in columns) return
    connection.createStatement().use { statement ->
        statement.execute("ALTER TABLE $TABLE_NAME ADD COLUMN $SCHEMA_HASH_COLUMN TEXT NULL")
    }
}

internal fun ResultSet.toJournalRow(): JournalRow = JournalRow(
    status = getString("status"),
    payload = getString("payload"),
    errorMessage = getString("error_message"),
    retryable = booleanOrNull("retryable"),
    attempt = getInt("attempt"),
    schemaHash = getString(SCHEMA_HASH_COLUMN),
)

/**
 * Maps the claimed candidate row to a [ClaimedRun]. The lease owner and
 * deadline are supplied by the journal (SQLite has no `RETURNING` lease
 * columns — the claiming statement writes exactly the values passed here).
 */
internal fun ResultSet.toClaimedRun(leasedBy: WorkerId, leaseUntil: Instant): ClaimedRun = ClaimedRun(
    workflowId = WorkflowId(getString("workflow_id")),
    stepName = getString("step_name"),
    attempt = getInt("attempt"),
    leasedBy = leasedBy,
    leaseUntil = leaseUntil,
)

/** Maps one timer row to its [TimerRecord]; an unknown status fails loudly. */
internal fun ResultSet.toTimerRecord(): TimerRecord {
    val statusName = getString("status")
    val status = TimerStatus.entries.firstOrNull { it.name == statusName }
        ?: error("corrupt timer row: unknown status '$statusName'")
    return TimerRecord(
        ref = TimerRef(WorkflowId(getString("workflow_id")), getString("timer_name")),
        dueAt = Instant.ofEpochMilli(getLong("due_at")),
        status = status,
    )
}
