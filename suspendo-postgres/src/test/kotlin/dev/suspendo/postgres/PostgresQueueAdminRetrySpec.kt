package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.util.UUID

/**
 * Admin `retry` over queue-started runs on real Postgres (issue #216): the
 * originating queue item is derived from the documented workflow-id format
 * (`queue:<name>:<itemId>`, parsed from the end — queue names may contain
 * colons) and requeued PENDING in the retry's own transaction, so the
 * reopened steps actually get a worker again. NOT_FOUND-tolerant: a
 * queue-shaped id with no matching item never fails the retry. `kill` is
 * deliberately the mirror: it must NOT requeue.
 */
class PostgresQueueAdminRetrySpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        test("retry of a failed queue run requeues the originating item and the resumed replay completes") {
            val q = "retry-queue-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
            var executions = 0
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1) {
                        executions++
                        if (executions == 1) error("boom on first execution")
                        step("handle") { "ok" }
                    },
                ),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.listQueueItems(q, QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
            TestPostgres.storedWorkflow(r1.workflowId).status shouldBe "FAILED"

            journal.retry(r1.workflowId) shouldBe AdminWriteResult.ACCEPTED

            // The item is the retry's lever: back to PENDING with a fresh budget,
            // so a worker claims it and the journaled workflow resumes.
            val requeued = journal.listQueueItems(q, QueueItemStatus.PENDING).single()
            requeued.itemId shouldBe r1.itemId
            requeued.attempts shouldBe 0
            TestPostgres.storedWorkflow(r1.workflowId).status shouldBe "RUNNING"

            poller.pollOnce()
            journal.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
            TestPostgres.storedWorkflow(r1.workflowId).status shouldBe "COMPLETED"
        }

        test("retry derives the item from the end even when the queue name contains colons") {
            val q = "retry:with:colons-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(QueueSpec<String>(q, maxConcurrency = 1) { error("boom") }),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }

            journal.retry(r1.workflowId) shouldBe AdminWriteResult.ACCEPTED
            journal.listQueueItems(q, QueueItemStatus.PENDING).single().itemId shouldBe r1.itemId
        }

        test("retry of a queue-shaped run without an item is NOT_FOUND-tolerant") {
            val wf = WorkflowId("queue:ghost-${UUID.randomUUID()}:999")
            Suspendo.workflow(wf, journal) { step("s") { "x" } }

            journal.retry(wf) shouldBe AdminWriteResult.ACCEPTED
        }

        test("retry of a non-queue run stays ACCEPTED with no queue interaction") {
            val wf = WorkflowId("plain-${UUID.randomUUID()}")
            Suspendo.workflow(wf, journal) { step("s") { "x" } }

            journal.retry(wf) shouldBe AdminWriteResult.ACCEPTED
        }

        test("kill of a failed queue run does NOT requeue the item") {
            val q = "kill-queue-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(QueueSpec<String>(q, maxConcurrency = 1) { error("boom") }),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.kill(r1.workflowId) shouldBe AdminWriteResult.ACCEPTED

            journal.listQueueItems(q, QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
            journal.listQueueItems(q, QueueItemStatus.PENDING).isEmpty() shouldBe true
        }
    }
})
