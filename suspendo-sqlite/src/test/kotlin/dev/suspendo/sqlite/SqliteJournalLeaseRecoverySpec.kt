package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.sql.DriverManager
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The claim's run-header terminality guard (issue #176, the SQLite twin of the
 * Postgres #60 fix pinned in `PostgresLeaseRecoverySpec`): a step row whose
 * run-header is COMPLETED or FAILED is never claimed, so an orphaned row a
 * replayed body no longer calls cannot loop claim → lease expiry → re-claim.
 * Headerless legacy rows (no `suspendo_workflows` row) stay claimable. Driven
 * by a [VirtualClock] — expiry is the clock moving past the lease, never a
 * sleep. Each test leaves its rows terminal (`claimNext` scans the whole
 * table, so non-terminal rows would leak into later tests' scans).
 */
class SqliteJournalLeaseRecoverySpec : FunSpec({

    val dir = TestSqlite.newDirectory("lease-recovery")
    val jdbcUrl = TestSqlite.fileUrl(dir)
    val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
    val journal = SqliteJournal(jdbcUrl, clock = clock)

    afterSpec {
        journal.close()
        dir.toFile().deleteRecursively()
    }

    fun ref(workflow: String, step: String = "charge") = StepRef(WorkflowId(workflow), step)

    test("a RUNNING step of a COMPLETED run is never claimed, even once its lease expires") {
        val r = ref("wf-recovery-done")
        journal.markRunning(r) // header RUNNING, live lease
        journal.markWorkflowCompleted(r.workflowId) // the replayed body finished without the step
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable but for the header
        journal.claimNext().shouldBeNull()
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("a RUNNING step of a FAILED run is never claimed, even once its lease expires") {
        val r = ref("wf-recovery-failed")
        journal.markRunning(r)
        journal.markWorkflowFailed(r.workflowId) // a host's terminal verdict after bounded attempts
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable but for the header
        journal.claimNext().shouldBeNull()
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("a step of a run whose header is RUNNING is claimed once its lease expires") {
        val r = ref("wf-recovery-running")
        journal.markRunning(r)
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable
        journal.claimNext().shouldNotBeNull().ref shouldBe r
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("a FAILED non-retryable step of a finished run is never claimed; headerless legacy rows stay claimable") {
        val dead = ref("wf-recovery-dead")
        val legacy = ref("wf-recovery-legacy")
        journal.markRunning(dead) // header RUNNING
        journal.fail(dead, StepOutcome.Failed("terminal", retryable = false)) // a claimable row (no lease)
        journal.markWorkflowCompleted(dead.workflowId)
        clock.advanceBy(1.seconds.toJavaDuration()) // stalest first: the dead row would sort ahead of legacy
        journal.fail(legacy, StepOutcome.Failed("written before run-headers existed", retryable = true)) // no header

        journal.claimNext().shouldNotBeNull().workflowId shouldBe legacy.workflowId // headerless row still claimable
        journal.claimNext().shouldBeNull() // the terminal header excludes the dead run
        // drain
        journal.complete(legacy, StepOutcome.Completed("1"))
        journal.complete(dead, StepOutcome.Completed("2"))
    }

    test("the claim scan keeps its index — the anti-join stays a header PK probe") {
        DriverManager.getConnection(jdbcUrl).use { connection ->
            // the statement's single parameter is the claim cutoff — inline a
            // literal so EXPLAIN sees the exact plan claimNext compiles
            connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN QUERY PLAN ${CLAIM_CANDIDATE.replace("?", "0")}").use { rows ->
                    val plan = buildString {
                        while (rows.next()) appendLine(rows.getString(4))
                    }
                    plan shouldContain "USING INDEX suspendo_step_journal_due" // the scan is not a table scan
                    plan shouldContain "SEARCH w USING INDEX sqlite_autoindex_suspendo_workflows_1" // the anti-join probes the header's PK
                }
            }
        }
    }
})
