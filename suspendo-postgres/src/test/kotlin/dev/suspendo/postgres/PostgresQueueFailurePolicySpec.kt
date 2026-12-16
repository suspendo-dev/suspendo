package dev.suspendo.postgres

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/**
 * Queue failure policy end-to-end on real Postgres (design notes, D18; issue #106):
 * the retry cap, the DEAD dead-letter transition, FIFO preserved across retries, and
 * the same-workflow resume across attempts — the retried item is the same workflow
 * resuming from its journal, not a new run.
 */
class PostgresQueueFailurePolicySpec : FunSpec({

    if (TestPostgres.available) {
        test("retry cap returns failed items to PENDING until attempts exceed the cap, then DEAD") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-retry-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()

            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 2, retryDelay = Duration.ZERO) {
                        error("boom")
                    },
                ),
            )

            repeat(2) { attempt ->
                shouldThrow<IllegalStateException> { poller.pollOnce() }
                val pending = journal.listQueueItems(q, QueueItemStatus.PENDING).single()
                pending.itemId shouldBe r1.itemId
                pending.attempts shouldBe attempt + 1
            }
            shouldThrow<IllegalStateException> { poller.pollOnce() }

            val dead = journal.listQueueItems(q, QueueItemStatus.DEAD).single()
            dead.itemId shouldBe r1.itemId
            dead.workflowId shouldBe r1.workflowId
            dead.attempts shouldBe 2
            journal.queueDepth(q) shouldBe 0L
            journal.listQueueItems(q, QueueItemStatus.PENDING) shouldBe emptyList()
        }

        test("a retried item keeps its deterministic workflow id and FIFO position") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-fifo-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val r2 = Suspendo.enqueue(journal, q, "healthy").shouldBeInstanceOf<EnqueueResult.Accepted>()

            val seen = mutableListOf<String>()
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) { payload ->
                        seen.add(payload)
                        if (payload == "flaky") error("boom")
                    },
                ),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }
            seen shouldBe listOf("flaky")

            // r2 was enqueued before r1's failure: it drains before r1's retry even though
            // r1 carries the smaller item id — a retried item never jumps the queue. The
            // retry failure exceeds maxFailures=1, so r1 dead-letters inside this scan.
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            seen shouldBe listOf("flaky", "healthy", "flaky")

            // r1 is DEAD (never claimed again), r2 is COMPLETED — nothing claimable
            poller.pollOnce() shouldBe emptyList()
            journal.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
            journal.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r2.itemId)
            journal.listQueueItems(q, QueueItemStatus.COMPLETED).single().workflowId shouldBe r2.workflowId
        }

        test("a retried item resumes the same journaled workflow — completed steps are skipped, not re-run") {
            val journal = PostgresJournal(TestPostgres.dataSource)
            val q = "pg-resume-${UUID.randomUUID()}"
            val r1 = Suspendo.enqueue(journal, q, "order-7").shouldBeInstanceOf<EnqueueResult.Accepted>()
            val workflowId = WorkflowId("queue:$q:${r1.itemId.value}")

            var stepARuns = 0
            var stepBRuns = 0
            val poller = QueuePoller(
                journal = journal,
                queues = listOf(
                    QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 3, retryDelay = Duration.ZERO) { payload ->
                        step("a") {
                            stepARuns++
                            "\"${payload.uppercase()}\""
                        }
                        step("b") {
                            stepBRuns++
                            if (stepBRuns == 1) error("boom on first execution")
                            "\"b-done\""
                        }
                    },
                ),
            )

            shouldThrow<IllegalStateException> { poller.pollOnce() }
            stepARuns shouldBe 1
            stepBRuns shouldBe 1
            TestPostgres.storedRow(StepRef(workflowId, "a")).status shouldBe "COMPLETED"

            poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)

            val completed = journal.listQueueItems(q, QueueItemStatus.COMPLETED).single()
            completed.itemId shouldBe r1.itemId
            completed.workflowId shouldBe workflowId
            completed.attempts shouldBe 1

            // the SAME workflow resumed: step a executed once in total (journal skip on the
            // resumed run), its journal row was never duplicated, step b ran on both executions
            stepARuns shouldBe 1
            stepBRuns shouldBe 2
            journal.lookup(StepRef(workflowId, "a")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "\"ORDER-7\""
            TestPostgres.journalRowCount(StepRef(workflowId, "a")) shouldBe 1
        }
    }
})
