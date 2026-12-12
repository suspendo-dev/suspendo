package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant

/**
 * Verifies the in-place upgrade that adds the run header's admin fence to a
 * pre-#223 SQLite journal (issue #223 — the SQLite analogue of the Postgres
 * `db/V11__run_fence.sql` additive column): a legacy-shaped `suspendo_workflows`
 * (no `fence` column) is `ALTER TABLE ADD COLUMN fence INTEGER NOT NULL DEFAULT 0`-ed
 * on open, every existing row lands at the default, and the guarded access
 * anchors 0 — fencing begins at the first admin write after the upgrade.
 */
class SqliteRunFenceMigrationSpec : FunSpec({

    test("a pre-223 header table gains the fence column in place and the guarded access anchors 0") {
        val dbFile = Files.createTempFile("suspendo-legacy-fence", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"
        val clock = VirtualClock(Instant.parse("2026-12-12T08:00:00Z"))

        // Provision the pre-#223 shape: a header table without the fence column
        // carrying one existing row, plus a completed step of the same run.
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE suspendo_workflows (
                        workflow_id TEXT    NOT NULL PRIMARY KEY,
                        status      TEXT    NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
                        updated_at  INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "INSERT INTO suspendo_workflows (workflow_id, status, updated_at) VALUES ('legacy-run', 'FAILED', 0)",
                )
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

        // Opening the journal upgrades the header table in place: the fence
        // column exists and the existing row landed at the DEFAULT 0.
        val journal = SqliteJournal(jdbcUrl, clock = clock)
        val wf = WorkflowId("legacy-run")
        journal.touchWorkflowHeader(wf) shouldBe WorkflowHeaderTouch(0)

        // The guarded access anchors 0 on the upgraded row and the run replays:
        // the seeded completion is skipped, not re-executed.
        val result = Suspendo.workflow(wf, journal) {
            step("a") { "re-executed" }
        }

        result shouldBe "\"done\""
        val recorded = journal.lookup(StepRef(wf, "a"))
        recorded.shouldBeInstanceOf<StepOutcome.Completed>()
        recorded.payload shouldBe "\"done\""
        // And the upgraded row keeps its fence across engine verdict writes.
        journal.touchWorkflowHeader(wf).shouldNotBeNull().fence shouldBe 0
    }
})
