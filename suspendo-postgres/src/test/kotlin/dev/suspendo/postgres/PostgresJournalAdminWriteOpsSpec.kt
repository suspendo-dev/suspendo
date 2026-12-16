package dev.suspendo.postgres

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlin.time.Duration.Companion.seconds

/**
 * Integration tests for [PostgresJournal]'s [dev.suspendo.core.AdminWriteOps]
 * capability against a real Testcontainers Postgres database.
 */
class PostgresJournalAdminWriteOpsSpec : FunSpec({

    fun journal(worker: String = "worker-a"): PostgresJournal =
        PostgresJournal(TestPostgres.dataSource, WorkerId(worker), leaseDuration = 30.seconds)

    if (TestPostgres.available) {
        beforeEach { TestPostgres.truncate() }

    test("retry on a failed run makes it adoptable and replays only failed steps") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-retry-1")
        j.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
        j.fail(StepRef(wf, "notify"), StepOutcome.Failed("smtp down", retryable = false))

        j.retry(wf) shouldBe AdminWriteResult.ACCEPTED

        val executed = mutableListOf<String>()
        val worker = PostgresWorker(journal("worker-b")) {
            step("charge") {
                executed += "charge"
                """{"paid":false}"""
            }
            step("notify") {
                executed += "notify"
                """{"sent":true}"""
            }
        }
        worker.adoptOnce().shouldNotBeNull().workflowId shouldBe wf

        executed shouldBe listOf("notify")
        j.lookup(StepRef(wf, "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe """{"paid": true}"""
        j.lookup(StepRef(wf, "notify")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe """{"sent": true}"""
    }

    test("retry on an orphaned run clears the expired lease") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-orphan")
        val ref = StepRef(wf, "charge")
        j.markRunning(ref)
        TestPostgres.shiftLease(ref, offsetSeconds = -10)

        j.retry(wf) shouldBe AdminWriteResult.ACCEPTED
        val row = TestPostgres.storedRow(ref)
        row.leasedBy.shouldBeNull()
        row.leaseUntil.shouldBeNull()
    }

    test("retry refuses a run with a live lease and leaves it untouched") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-live")
        val ref = StepRef(wf, "charge")
        j.markRunning(ref)

        j.retry(wf) shouldBe AdminWriteResult.LIVE_LEASE
        TestPostgres.storedRow(ref).leasedBy shouldBe "worker-a"
    }

    test("retry returns NOT_FOUND for an unknown workflow id") {
        journal().retry(WorkflowId("wf-missing")) shouldBe AdminWriteResult.NOT_FOUND
    }

    test("kill marks non-completed steps non-retryable FAILED and prevents future adoption") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-kill-1")
        val completedRef = StepRef(wf, "charge")
        val runningRef = StepRef(wf, "notify")
        j.complete(completedRef, StepOutcome.Completed("\"ok\""))
        j.markRunning(runningRef)
        TestPostgres.shiftLease(runningRef, offsetSeconds = -10)

        j.kill(wf) shouldBe AdminWriteResult.ACCEPTED

        // Completed step is untouched.
        TestPostgres.storedRow(completedRef).status shouldBe StepStatus.COMPLETED.name

        // Non-completed step is marked non-retryable FAILED with lease cleared.
        val killedRow = TestPostgres.storedRow(runningRef)
        killedRow.status shouldBe StepStatus.FAILED.name
        killedRow.retryable shouldBe false
        killedRow.leasedBy.shouldBeNull()
        killedRow.leaseUntil.shouldBeNull()

        // Workers never adopt a killed run — the run-header is finalized too (issue #60).
        TestPostgres.storedWorkflow(wf).status shouldBe StepStatus.FAILED.name
        journal("worker-b").claimNext().shouldBeNull()
    }

    test("kill refuses a run with a live lease and returns NOT_FOUND for unknown runs") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-live-kill")
        val ref = StepRef(wf, "charge")
        j.markRunning(ref)

        j.kill(wf) shouldBe AdminWriteResult.LIVE_LEASE
        TestPostgres.storedRow(ref).status shouldBe StepStatus.RUNNING.name
        j.kill(WorkflowId("wf-missing")) shouldBe AdminWriteResult.NOT_FOUND
    }

    test("kill finalizes the run-header FAILED and retry reopens it RUNNING (issue #60)") {
        val j = journal("worker-a")
        val wf = WorkflowId("wf-kill-header")
        val ref = StepRef(wf, "charge")
        j.markRunning(ref)
        TestPostgres.shiftLease(ref, offsetSeconds = -10)

        j.kill(wf) shouldBe AdminWriteResult.ACCEPTED
        TestPostgres.storedWorkflow(wf).status shouldBe StepStatus.FAILED.name
        journal("worker-b").claimNext().shouldBeNull() // the FAILED header excludes the run

        j.retry(wf) shouldBe AdminWriteResult.ACCEPTED
        TestPostgres.storedWorkflow(wf).status shouldBe StepStatus.RUNNING.name
        journal("worker-b").claimNext().shouldNotBeNull().workflowId shouldBe wf // adoptable again
    }
    }
})
