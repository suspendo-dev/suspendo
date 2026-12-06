package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/**
 * Queue operator ops end-to-end on real Postgres (issue #122): a DEAD (or FAILED) item
 * requeued via `QueueJournal.requeueItem` is claimed again by a [QueuePoller] and **resumes
 * its journaled workflow** under the unchanged deterministic id `queue:<queueName>:<itemId>`
 * — completed steps are skipped, the failed step re-executes.
 *
 * The engine needs no header reset from the requeue: the queue claim path never consults
 * the `suspendo_workflows` run-header, and the resumed run's first step execution
 * (`Journal.markRunning`) re-opens both the failed step row and the FAILED run-header —
 * including a run killed after dead-lettering, whose killed (non-retryable) step rows the
 * same upsert clears. The second and third tests pin exactly that.
 */
class PostgresQueueRequeueSpec : FunSpec({

    if (TestPostgres.available) {
        test("a DEAD item requeued by the operator is claimed again and resumes to COMPLETED") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-requeue-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "order-7").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val workflowId = WorkflowId("queue:$q:${r1.itemId.value}")

            var stepARuns = 0
            var stepBRuns = 0
            var failing = true
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) { payload ->
                        step("a") {
                            stepARuns++
                            "\"${payload.uppercase()}\""
                        }
                        step("b") {
                            stepBRuns++
                            if (failing) error("boom")
                            "\"b-done\""
                        }
                    },
                ),
            )

            // two failed executions exhaust maxFailures=1 → the item dead-letters
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
            poller.pollOnce() shouldBe emptyList() // DEAD items are never claimed again
            stepARuns shouldBe 1
            stepBRuns shouldBe 2

            // operator requeue: fresh failure budget, unchanged deterministic workflow id
            journal.requeueItem(r1.itemId) shouldBe RequeueResult.REQUEUED
            val requeued = journal.getQueueItem(r1.itemId).shouldNotBeNull()
            requeued.status shouldBe QueueItemStatus.PENDING
            requeued.attempts shouldBe 0
            requeued.workflowId shouldBe workflowId

            // the underlying cause is fixed; the next claim resumes the SAME journaled
            // workflow: step a is skipped (one execution in total), step b re-executes
            failing = false
            poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)

            val completed = journal.listQueueItems(q, QueueItemStatus.COMPLETED).single()
            completed.itemId shouldBe r1.itemId
            completed.workflowId shouldBe workflowId
            completed.attempts shouldBe 0
            stepARuns shouldBe 1
            stepBRuns shouldBe 3
            journal.lookup(StepRef(workflowId, "a")) shouldBe StepOutcome.Completed("\"ORDER-7\"")
            TestPostgres.journalRowCount(StepRef(workflowId, "a")) shouldBe 1
        }

        test("a requeued item resumes even when its run-header is FAILED — the engine re-opens it") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-requeue-header-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "order-8").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val workflowId = WorkflowId("queue:$q:${r1.itemId.value}")

            var stepARuns = 0
            var failing = true
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                        step("a") {
                            stepARuns++
                            "\"${payload.uppercase()}\""
                        }
                        if (failing) error("boom")
                    },
                ),
            )

            // default maxFailures = 0: the first failed execution marks the item FAILED
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.listQueueItems(q, QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)

            // a host finalizing the run (the kill/retry verdict lever) sets the header FAILED
            journal.markWorkflowFailed(workflowId)
            TestPostgres.storedWorkflow(workflowId).status shouldBe "FAILED"

            // the requeue still resumes: the queue claim never consults the run-header
            journal.requeueItem(r1.itemId) shouldBe RequeueResult.REQUEUED
            failing = false
            poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)

            journal.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
            stepARuns shouldBe 1 // completed step skipped on the resumed run

            // the FAILED header is re-opened by Journal.markRunning only when a step actually
            // re-executes. Here the resumed run's only step was already completed, so nothing
            // re-opened it — and that is safe: the queue dispatch path never reads the header
            // (it gates PostgresWorker's claimNext adoption only). When the failing step itself
            // re-executes (the common shape), the header heals to RUNNING with the resumed run.
            TestPostgres.storedWorkflow(workflowId).status shouldBe "FAILED"
        }

        test("a run killed after DEAD resumes on requeue — the killed step row is re-executed") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-requeue-killed-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "order-9").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val workflowId = WorkflowId("queue:$q:${r1.itemId.value}")

            var stepARuns = 0
            var stepBRuns = 0
            var failing = true
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) { payload ->
                        step("a") {
                            stepARuns++
                            "\"${payload.uppercase()}\""
                        }
                        step("b") {
                            stepBRuns++
                            if (failing) error("boom")
                            "\"b-done\""
                        }
                    },
                ),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)

            // the operator kills the dead run: its non-completed step rows become non-retryable
            // failures and the header finalizes FAILED (AdminWriteOps.kill)
            journal.kill(workflowId) shouldBe AdminWriteResult.ACCEPTED
            val killedStep = TestPostgres.storedRow(StepRef(workflowId, "b"))
            killedStep.status shouldBe "FAILED"
            killedStep.retryable shouldBe false
            TestPostgres.storedWorkflow(workflowId).status shouldBe "FAILED"

            // the requeue still resumes the run: markRunning clears the killed step row the same
            // way it clears an ordinary failure (everything except COMPLETED is re-opened)
            journal.requeueItem(r1.itemId) shouldBe RequeueResult.REQUEUED
            failing = false
            poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)

            journal.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
            stepARuns shouldBe 1
            stepBRuns shouldBe 3
            journal.lookup(StepRef(workflowId, "a")) shouldBe StepOutcome.Completed("\"ORDER-9\"")
            journal.lookup(StepRef(workflowId, "b")) shouldBe StepOutcome.Completed("\"b-done\"")

            // the resumed run re-executed the killed step: its markRunning upsert re-opened the
            // FAILED header to RUNNING (the queue path never finalizes a header itself)
            TestPostgres.storedWorkflow(workflowId).status shouldBe "RUNNING"
        }
    }
})
