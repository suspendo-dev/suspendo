package dev.suspendo.sqlite

import dev.suspendo.core.QueueItemStatus
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant

/**
 * Verifies the in-place rebuild that upgrades pre-failure-policy SQLite queue tables
 * (D18, issue #106): a 0.4-shaped `suspendo_queue_items` (no `attempts` column, status
 * CHECK without DEAD) is rebuilt on open with every row carried over at attempts = 0,
 * after which the failure-policy operations work.
 */
class SqliteQueueFailurePolicyMigrationSpec : FunSpec({

    test("a 0.4-shaped queue table is rebuilt in place and supports the failure policy") {
        val dbFile = Files.createTempFile("suspendo-legacy-queue", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"

        // provision the pre-0.5 shape: no attempts column, no DEAD status arm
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
                        status            TEXT    NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
                        leased_by         TEXT    NULL,
                        lease_until       INTEGER NULL,
                        enqueued_at       INTEGER NOT NULL,
                        updated_at        INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "INSERT INTO suspendo_queue_items " +
                        "(queue_name, deduplication_key, workflow_id, payload, status, enqueued_at, updated_at) " +
                        "VALUES ('legacy', NULL, 'queue:legacy:1', NULL, 'PENDING', 1000, 1000)",
                )
            }
        }

        val clock = VirtualClock(Instant.ofEpochMilli(10_000))
        val journal = SqliteJournal(jdbcUrl, clock = clock)
        val legacy = journal.listQueueItems("legacy").single()
        legacy.itemId.value shouldBe 1L
        legacy.attempts shouldBe 0

        // failure policy on the rebuilt table: claim -> retry -> re-claim -> dead-letter
        val first = journal.claimNextItem(
            "legacy",
            maxConcurrency = 1,
            workerId = "w1",
            leaseDuration = Duration.ofSeconds(30),
        )
        first.shouldNotBeNull()
        journal.retryItem(first.itemId, retryDelay = Duration.ZERO)

        val retried = journal.listQueueItems("legacy", QueueItemStatus.PENDING).single()
        retried.attempts shouldBe 1

        val second = journal.claimNextItem(
            "legacy",
            maxConcurrency = 1,
            workerId = "w2",
            leaseDuration = Duration.ofSeconds(30),
        )
        second.shouldNotBeNull()
        second.attempts shouldBe 1

        journal.deadLetterItem(second.itemId)
        journal.listQueueItems("legacy", QueueItemStatus.DEAD).single().itemId shouldBe legacy.itemId
        journal.queueDepth("legacy") shouldBe 0L
        journal.close()
    }
})
