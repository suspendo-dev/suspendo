package dev.suspendo.sqlite

import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractEventJournalContract
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.sql.DriverManager
import java.time.Instant
import java.util.UUID

/**
 * Shared [AbstractEventJournalContract] (D21) against [SqliteJournal] as the
 * third backend: the injected [VirtualClock] writes `published_at` (the
 * embedded divergence — SQLite has no database clock, no wall-time reads), and
 * the storage-level row-count seam reads `suspendo_workflow_events` straight
 * from the table.
 */
class SqliteJournalEventContractSpec : AbstractEventJournalContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock).also { current.latest = it } },
    countEventRows = { journal, workflowId, eventName ->
        checkNotNull(current.latest).storedEventRowCount(workflowId, eventName)
    },
) {

    init {
        test("a pre-events journal file gains the events table in place on open and publishes over it") {
            val jdbcUrl = TestSqlite.fileUrl(TestSqlite.newDirectory("events-upgrade"))

            // Provision the file with this journal, then strip the events table —
            // the exact schema a journal file written before D21 carries.
            val legacy = SqliteJournal(jdbcUrl, clock = clock)
            legacy.close()
            DriverManager.getConnection(jdbcUrl).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP TABLE IF EXISTS $WORKFLOW_EVENTS_TABLE_NAME")
                }
            }
            eventsTablePresent(jdbcUrl) shouldBe false

            // Reopening provisions the table in place and the event path works on it.
            val journal = SqliteJournal(jdbcUrl, clock = clock)
            try {
                eventsTablePresent(jdbcUrl) shouldBe true
                val wf = WorkflowId("events-upgrade-${UUID.randomUUID()}")
                val record = journal.publishEventRecord(wf, "progress", """"after-upgrade"""")
                record.eventName shouldBe "progress"
                journal.storedEventRowCount(wf, "progress") shouldBe 1
            } finally {
                journal.close()
            }
        }
    }

    /** Whether the `suspendo_workflow_events` table exists in the file database at [jdbcUrl]. */
    private fun eventsTablePresent(jdbcUrl: String): Boolean =
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'table' AND name = '$WORKFLOW_EVENTS_TABLE_NAME'",
                ).use { rows -> rows.next() }
            }
        }

    private companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-05T10:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the row-count seam. */
        private val current = CurrentSqliteEventJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the row-count seam. */
private class CurrentSqliteEventJournal {
    var latest: SqliteJournal? = null
}
