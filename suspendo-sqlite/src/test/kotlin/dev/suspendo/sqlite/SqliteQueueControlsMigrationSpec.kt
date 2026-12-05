package dev.suspendo.sqlite

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant

/**
 * Verifies the in-place upgrade that adds the queue-controls columns to pre-V10 SQLite
 * queue tables (design notes, D22; issue #167): a 0.7-shaped `suspendo_queue_items`
 * (with `attempts`, without `priority` / `claimed_at`, pre-D22 pending index) is
 * upgraded on open — both columns added in place (`priority` defaults 0), the stale
 * pending index dropped and recreated at the prioritized shape, and every new engine
 * behavior (priority claim order, the rate gate on `claimed_at`, bounded depth)
 * working afterwards.
 */
class SqliteQueueControlsMigrationSpec : FunSpec({

    test("a 0.7-shaped queue table is upgraded in place and supports the queue controls") {
        val dbFile = Files.createTempFile("suspendo-legacy-queue-controls", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"

        // provision the 0.7 shape: attempts present, no priority, no claimed_at, pre-D22 index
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
                        attempts          INTEGER NOT NULL DEFAULT 0
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "CREATE INDEX suspendo_queue_items_pending " +
                        "ON suspendo_queue_items (queue_name, updated_at ASC, item_id ASC) WHERE status = 'PENDING'",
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

        // existing rows ride along at the documented defaults
        val legacy = journal.listQueueItems("legacy").single()
        legacy.itemId.value shouldBe 1L
        legacy.priority shouldBe 0
        legacy.claimedAt.shouldBeNull()

        // the pending index was recreated at the D22 shape
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT sql FROM sqlite_master WHERE type = 'index' AND name = 'suspendo_queue_items_pending'",
                ).use { rs ->
                    check(rs.next())
                    rs.getString("sql") shouldContain "priority DESC"
                }
            }
        }

        // priority enqueue + claim order works on the upgraded table
        journal.enqueue("legacy", "high", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()
        val first = journal.claimNextItem(
            "legacy",
            maxConcurrency = 2,
            workerId = "w1",
            leaseDuration = Duration.ofSeconds(30),
        )
        first.shouldNotBeNull()
        first.priority shouldBe 5
        first.claimedAt.shouldNotBeNull()

        // bounded depth works on the upgraded table
        journal.enqueue("depth", "one", maxDepth = 1L).shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.enqueue("depth", "two", maxDepth = 1L).shouldBeInstanceOf<EnqueueResult.Refused>()

        // the rate gate works on the upgraded table (claimed_at counts launches)
        journal.enqueue("rate", "a")
        journal.enqueue("rate", "b")
        val rateClaim: suspend (String) -> QueueItemRecord? = { worker ->
            journal.claimNextItem(
                "rate",
                maxConcurrency = 2,
                workerId = worker,
                leaseDuration = Duration.ofSeconds(30),
                maxLaunchesPerSecond = 1,
            )
        }
        rateClaim("w1").shouldNotBeNull()
        rateClaim("w2").shouldBeNull()

        journal.close()
    }

    test("a claimed item keeps its priority through retry and requeue on the final-shape table") {
        val clock = VirtualClock(Instant.ofEpochMilli(20_000))
        val journal = SqliteJournal("jdbc:sqlite::memory:", clock = clock)
        val enqueued = journal.enqueue("prio", "x", priority = 7).shouldBeInstanceOf<EnqueueResult.Accepted>()

        val claimed = journal.claimNextItem("prio", maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
        claimed.shouldNotBeNull()
        claimed.priority shouldBe 7
        journal.retryItem(claimed.itemId, retryDelay = Duration.ZERO)

        val pending = journal.listQueueItems("prio", QueueItemStatus.PENDING).single()
        pending.priority shouldBe 7

        journal.failItem(pending.itemId)
        journal.requeueItem(pending.itemId) shouldBe RequeueResult.REQUEUED
        journal.getQueueItem(enqueued.itemId).shouldNotBeNull().priority shouldBe 7
        journal.close()
    }
})
