package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRunListingContract
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * The optional run-listing capability contract (issue #26) against a real
 * Postgres (Testcontainers; requires a Docker daemon — see the module README).
 * The factory resets the shared table per case so listings are asserted
 * against a known-empty store. Postgres owns leases, so the contract's
 * lease-surfacing case runs too.
 *
 * Postgres records timestamps, so the contract's issue-#287
 * `since`-pagination cases run: the seeding seam journals the run's step and
 * then stamps its `updated_at` **inside Postgres** (the database clock owns
 * the column, so the stamp must happen in database time — the
 * `ageWorkflowHeaders` pattern) to the exact instant the case asks for; no
 * case sleeps.
 */
class PostgresJournalRunListingSpec : AbstractRunListingContract<PostgresJournal>(
    {
        if (TestPostgres.available) {
            TestPostgres.truncate()
            PostgresJournal(TestPostgres.dataSource)
        } else {
            null
        }
    },
    hasLeases = true,
    seedRunWithActivity = { journal, workflowId, at ->
        journal.complete(StepRef(workflowId, "charge"), StepOutcome.Completed(null))
        stampJournalActivity(workflowId, at)
    },
)

/**
 * Moves every journal row of [workflowId] to the exact [at] instant inside
 * Postgres — the deterministic activity stamp the pagination contract seeds
 * with, in database time.
 */
private fun stampJournalActivity(workflowId: WorkflowId, at: Instant) {
    TestPostgres.withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $TABLE_NAME SET updated_at = ? WHERE workflow_id = ?",
        ).use { statement ->
            statement.setObject(1, OffsetDateTime.ofInstant(at, ZoneOffset.UTC))
            statement.setString(2, workflowId.value)
            statement.executeUpdate()
        }
    }
}
