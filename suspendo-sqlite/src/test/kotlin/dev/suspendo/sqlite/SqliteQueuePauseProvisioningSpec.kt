package dev.suspendo.sqlite

import dev.suspendo.core.EnqueueResult
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant

/**
 * Verifies the in-place provisioning of the pause controls table (issue #291): a
 * journal file created before the pause gate — no `suspendo_queue_controls` at all —
 * gains it on open (the rerunnable resource DDL's `IF NOT EXISTS`, the same pattern
 * that carried the schedules, signals, and workflow-events tables), and the pause
 * gate works on the upgraded file with the pre-existing rows untouched.
 */
class SqliteQueuePauseProvisioningSpec : FunSpec({

    test("a pre-pause journal file gains the controls table on open and the pause gate works") {
        val dbFile = Files.createTempFile("suspendo-legacy-queue-pause", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"
        val clock = VirtualClock(Instant.parse("2026-12-18T08:00:00Z"))

        // Provision the pre-pause shape: the journal file carries queue rows but no
        // controls table at all (what a pre-#291 database looks like).
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE suspendo_queue_items (
                        item_id           INTEGER PRIMARY KEY AUTOINCREMENT,
                        queue_name        TEXT    NOT NULL,
                        deduplication_key TEXT    NULL,
                        workflow_id       TEXT    NOT NULL UNIQUE,
                        payload           TEXT    NULL,
                        status            TEXT    NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD')),
                        leased_by         TEXT    NULL,
                        lease_until       INTEGER NULL,
                        enqueued_at       INTEGER NOT NULL,
                        updated_at        INTEGER NOT NULL,
                        attempts          INTEGER NOT NULL DEFAULT 0,
                        priority          INTEGER NOT NULL DEFAULT 0,
                        claimed_at        INTEGER NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "INSERT INTO suspendo_queue_items (queue_name, workflow_id, payload, status, enqueued_at, updated_at) " +
                        "VALUES ('legacy', 'queue:legacy:1', '\"x\"', 'PENDING', 0, 0)",
                )
            }
        }

        // Opening the journal provisions the controls table in place; the legacy row is
        // untouched and the never-paused queue reads as not paused.
        val journal = SqliteJournal(jdbcUrl, clock = clock)
        journal.isQueuePaused("legacy") shouldBe false

        // The gate works on the upgraded file: pause claims nothing, resume re-claims
        // the pre-existing row.
        journal.pauseQueue("legacy") shouldBe true
        journal.isQueuePaused("legacy") shouldBe true
        journal.claimNextItem("legacy", maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
            .shouldBeNull()

        journal.resumeQueue("legacy") shouldBe true
        val claimed = journal.claimNextItem("legacy", maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
        claimed.shouldNotBeNull()

        // A pause write creates the row once; a fresh open over the same file keeps it.
        journal.pauseQueue("legacy") shouldBe true
        val reopened = SqliteJournal(jdbcUrl, clock = clock)
        reopened.isQueuePaused("legacy") shouldBe true
        reopened.enqueue("legacy", """{"y":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
        reopened.claimNextItem("legacy", maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
            .shouldBeNull()
    }
})
