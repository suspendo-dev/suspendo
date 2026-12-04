package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRetentionJournalContract
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.DriverManager
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Shared [AbstractRetentionJournalContract] (D20) against [SqliteJournal]:
 * the cutoff is judged by the journal's injected [VirtualClock] (the embedded
 * divergence — SQLite has no database clock), and aging rewrites the stored
 * header write instants through the journal's own connection, the SQLite
 * analogue of the Postgres spec's in-SQL aging. The current journal is parked
 * in a companion holder because the constructor lambdas run while the spec
 * instance is still initializing (same shape as the testkit wiring).
 */
class SqliteJournalRetentionContractSpec : AbstractRetentionJournalContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock).also { current.latest = it } },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {

    init {
        test("the injected virtual clock drives the cutoff — advancing past the retention makes a terminal run prunable") {
            val virtualClock = VirtualClock(Instant.parse("2026-12-01T00:00:00Z"))
            val journal = SqliteJournal("jdbc:sqlite::memory:", clock = virtualClock)
            try {
                val wf = WorkflowId("retention-virtual-${UUID.randomUUID()}")
                journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
                journal.finishScheduledRun(wf, completed = true)

                // At the write instant the header is younger than the retention window.
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 0
                Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10).prunedRuns shouldBe 0

                // Only the virtual clock moves — two hours pass with no wall-clock read.
                virtualClock.advanceBy(Duration.ofHours(2))
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 1

                val result = Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10)
                result.prunedRuns shouldBe 1
                journal.lookup(StepRef(wf, "charge")).shouldBeNull()
            } finally {
                journal.close()
            }
        }

        test("a pre-retention journal file gets the two D20 indexes in place on open and prunes correctly") {
            val jdbcUrl = TestSqlite.fileUrl(TestSqlite.newDirectory("retention-upgrade"))

            // Provision the file with a pre-D20 journal, then strip the two retention
            // indexes — the exact schema a journal file written before D20 carries.
            val virtualClock = VirtualClock(Instant.parse("2026-12-01T00:00:00Z"))
            val legacy = SqliteJournal(jdbcUrl, clock = virtualClock)
            val wf = WorkflowId("retention-legacy")
            legacy.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
            legacy.finishScheduledRun(wf, completed = true)
            legacy.close()
            DriverManager.getConnection(jdbcUrl).use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP INDEX IF EXISTS suspendo_workflows_prunable")
                    statement.execute("DROP INDEX IF EXISTS suspendo_signals_workflow")
                }
            }
            retentionIndexNames(jdbcUrl) shouldBe emptySet()

            // Reopening provisions both indexes in place and the prune path works.
            virtualClock.advanceBy(Duration.ofHours(2))
            val journal = SqliteJournal(jdbcUrl, clock = virtualClock)
            try {
                retentionIndexNames(jdbcUrl) shouldBe
                    setOf("suspendo_workflows_prunable", "suspendo_signals_workflow")
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 1
                Suspendo.prune(journal, PRUNE_RETENTION, batchSize = 10).prunedRuns shouldBe 1
                journal.lookup(StepRef(wf, "charge")).shouldBeNull()
            } finally {
                journal.close()
            }
        }

        test("the in-transaction header re-check still refuses a non-terminal run — the kept D20 guard") {
            val jdbcUrl = TestSqlite.fileUrl(TestSqlite.newDirectory("retention-recheck"))
            val virtualClock = VirtualClock(Instant.parse("2026-12-01T00:00:00Z"))
            val journal = SqliteJournal(jdbcUrl, clock = virtualClock)
            try {
                // Children exist, but the header is RUNNING (never finalized, aged past
                // any cutoff): the run is not prunable, and even a pruneRun that already
                // deleted the children must lose the re-check and roll back.
                val wf = WorkflowId("retention-recheck-${UUID.randomUUID()}")
                journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
                DriverManager.getConnection(jdbcUrl).use { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at) " +
                                "VALUES ('$wf', '${StepStatus.RUNNING.name}', 1000)",
                        )
                    }
                }

                val cutoff = virtualClock.now().minus(PRUNE_RETENTION).toEpochMilli()
                DriverManager.getConnection(jdbcUrl).use { connection ->
                    connection.autoCommit = false
                    try {
                        SqliteRetentionStore.pruneRun(connection, wf, cutoff) shouldBe null
                    } finally {
                        // The caller's abort path: roll the whole run's deletes back.
                        connection.rollback()
                        connection.autoCommit = true
                    }
                }

                // Children restored by the rollback — nothing half-deleted.
                journal.lookup(StepRef(wf, "charge")).shouldBeInstanceOf<StepOutcome.Completed>()
                Suspendo.countPrunable(journal, PRUNE_RETENTION) shouldBe 0
            } finally {
                journal.close()
            }
        }
    }

    /** Index names of the two D20 retention indexes present in the file database at [jdbcUrl]. */
    private fun retentionIndexNames(jdbcUrl: String): Set<String> =
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery(
                    "SELECT name FROM sqlite_master WHERE type = 'index' AND name IN " +
                        "('suspendo_workflows_prunable', 'suspendo_signals_workflow')",
                ).use { rows ->
                    buildSet {
                        while (rows.next()) add(rows.getString("name"))
                    }
                }
            }
        }

    private companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-03T10:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        private val current = CurrentSqliteRetentionJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentSqliteRetentionJournal {
    var latest: SqliteJournal? = null
}
