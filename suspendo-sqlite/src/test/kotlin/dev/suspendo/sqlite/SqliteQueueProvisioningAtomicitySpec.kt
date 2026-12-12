package dev.suspendo.sqlite

import dev.suspendo.core.QueueItemId
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException
import java.sql.Statement
import java.time.Instant

/**
 * The queue rebuild's atomicity (issue #243 finding 3): the in-place pre-failure-policy
 * rebuild runs as ONE transaction — a failure between its statements (a crash
 * mid-provision) rolls the whole rebuild back, leaving the legacy table and its rows
 * intact for the next successful open, instead of stranding them in a half-shaped
 * schema the journal silently ignores.
 */
class SqliteQueueProvisioningAtomicitySpec : FunSpec({

    test("a failure mid-rebuild rolls back: the legacy table and its rows survive") {
        val dbFile = Files.createTempFile("suspendo-queue-atomicity", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"

        // the pre-0.5 shape with one live item row (the SqliteQueueFailurePolicyMigrationSpec shape)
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

        // a crash right after the rename, before the rebuild's create/copy/drop
        DriverManager.getConnection(jdbcUrl).use { raw ->
            val crashing = CrashAfterRenameConnection(raw)
            shouldThrow<SQLException> { ensureSqliteSchema(crashing) }
        }

        // the rollback: the legacy table is back at its original shape with its row
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("PRAGMA table_info(suspendo_queue_items)").use { rows ->
                    val columns = buildList {
                        while (rows.next()) add(rows.getString("name"))
                    }
                    columns shouldNotContain QUEUE_ATTEMPTS_COLUMN
                }
                statement.executeQuery("SELECT COUNT(*) FROM suspendo_queue_items").use { rows ->
                    check(rows.next())
                    rows.getInt(1) shouldBe 1
                }
            }
        }

        // the next successful open migrates the intact legacy table cleanly
        val clock = VirtualClock(Instant.ofEpochMilli(10_000))
        SqliteJournal(jdbcUrl, clock = clock).use { journal ->
            journal.listQueueItems("legacy").singleOrNull().shouldNotBeNull()
            journal.getQueueItem(QueueItemId(1)).shouldNotBeNull()
        }
    }
})

/** Delegates everything to [delegate]; the rebuild's CREATE TABLE statement "crashes". */
private class CrashAfterRenameConnection(private val delegate: Connection) : Connection by delegate {
    override fun createStatement(): Statement {
        val inner = delegate.createStatement()
        return object : Statement by inner {
            override fun execute(sql: String): Boolean {
                if (sql.contains("CREATE TABLE suspendo_queue_items")) {
                    throw SQLException("simulated crash mid-provision")
                }
                return inner.execute(sql)
            }
        }
    }
}
