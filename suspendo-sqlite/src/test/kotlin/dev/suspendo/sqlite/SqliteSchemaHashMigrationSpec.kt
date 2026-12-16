package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant

/**
 * Verifies the in-place upgrade that adds the step journal's `schema_hash`
 * column (D10 v2, issue #267 — the SQLite analogue of the Postgres
 * `db/V12__add_step_schema_hash.sql` additive column): a legacy-shaped
 * `suspendo_step_journal` (no `schema_hash` column) is
 * `ALTER TABLE ADD COLUMN schema_hash TEXT NULL`-ed on open, every existing
 * row keeps NULL — a pre-guardrail completion never gains a hash — and the
 * engine records the hash with every new completion after the upgrade.
 */
class SqliteSchemaHashMigrationSpec : FunSpec({

    test("a pre-D10-v2 step journal gains the schema_hash column in place and legacy rows keep NULL") {
        val dbFile = Files.createTempFile("suspendo-legacy-schema-hash", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"
        val clock = VirtualClock(Instant.parse("2026-12-16T08:00:00Z"))

        // Provision the pre-D10-v2 shape: a step journal without the schema_hash
        // column, carrying one completed step of one run.
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE suspendo_step_journal (
                        workflow_id   TEXT    NOT NULL,
                        step_name     TEXT    NOT NULL,
                        status        TEXT    NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
                        payload       TEXT    NULL,
                        error_message TEXT    NULL,
                        retryable     INTEGER NULL,
                        attempt       INTEGER NOT NULL DEFAULT 1,
                        updated_at    INTEGER NOT NULL,
                        leased_by     TEXT    NULL,
                        lease_until   INTEGER NULL,
                        PRIMARY KEY (workflow_id, step_name)
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "INSERT INTO suspendo_step_journal (workflow_id, step_name, status, payload, attempt, updated_at) " +
                        "VALUES ('legacy-run', 'a', 'COMPLETED', '\"done\"', 1, 0)",
                )
            }
        }

        // Opening the journal upgrades the table in place: the pre-guardrail row
        // keeps NULL, and a new completion records the hash beside its payload.
        val journal = SqliteJournal(jdbcUrl, clock = clock)
        journal
            .lookup(StepRef(WorkflowId("legacy-run"), "a"))
            .shouldBeInstanceOf<StepOutcome.Completed>()
            .schemaHash.shouldBeNull()

        Suspendo.workflow(WorkflowId("legacy-run"), journal) {
            step<String>("fresh") { "typed value" }
        }

        val fresh = journal
            .lookup(StepRef(WorkflowId("legacy-run"), "fresh"))
            .shouldBeInstanceOf<StepOutcome.Completed>()
        fresh.payload shouldBe "\"typed value\""
        fresh.schemaHash.shouldNotBeNull()
    }
})
