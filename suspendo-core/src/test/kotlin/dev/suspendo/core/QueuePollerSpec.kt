package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.time.Instant

/** Unit tests for [Suspendo.enqueue], [QueueSpec], and [QueuePoller] (design notes, D18). */
class QueuePollerSpec : FunSpec({

    test("Suspendo.enqueue and QueuePoller fail fast with UnsupportedOperationException on unsupported journal") {
        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null
            override suspend fun markRunning(ref: StepRef) = Unit
            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }
        shouldThrow<UnsupportedOperationException> {
            Suspendo.enqueue(bareJournal, "emails", "hello")
        }
        shouldThrow<UnsupportedOperationException> {
            QueuePoller(bareJournal, listOf(QueueSpec<String>("emails", maxConcurrency = 1) {}))
        }
    }

    test("QueuePoller executes enqueued items in FIFO order under deterministic workflow ids") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "emails", "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val r2 = Suspendo.enqueue(journal, "emails", "b").shouldBeInstanceOf<EnqueueResult.Accepted>()

        val seen = mutableListOf<Pair<WorkflowId, String?>>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("emails", maxConcurrency = 2) { payload ->
                    val v = step("handle") { payload.uppercase() }
                    seen.add(workflowId to v)
                },
            ),
        )

        val claimed = poller.pollOnce()
        claimed.map { it.itemId } shouldBe listOf(r1.itemId, r2.itemId)
        seen shouldBe listOf(r1.workflowId to "A", r2.workflowId to "B")
        journal.listQueueItems("emails", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId, r2.itemId)
    }

    test("QueueSpec rejects a non-positive maxLaunchesPerSecond and a non-positive enqueue maxDepth") {
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("emails", maxConcurrency = 1, maxLaunchesPerSecond = 0) {}
        }
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("emails", maxConcurrency = 1, maxLaunchesPerSecond = -3) {}
        }
        val journal = FakeQueueJournal()
        shouldThrow<IllegalArgumentException> { Suspendo.enqueue(journal, "emails", "x", maxDepth = 0L) }
        shouldThrow<IllegalArgumentException> { Suspendo.enqueue(journal, "emails", "x", maxDepth = -1L) }
    }

    test("QueueSpec maxLaunchesPerSecond gates the scan: pollOnce claims at most the window budget") {
        val journal = FakeQueueJournal()
        repeat(3) { n -> Suspendo.enqueue(journal, "gated", "p$n") }

        // the poller passes the spec's rate cap to every claim: after the first launch
        // the trailing window is full, so the scan claims exactly one item and stops
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("gated", maxConcurrency = 3, maxLaunchesPerSecond = 1) {
                    step("handle") { it }
                },
            ),
        )
        val claimed = poller.pollOnce()
        claimed shouldHaveSize 1
        journal.queueDepth("gated") shouldBe 2L
    }

    test("QueuePoller claims prioritized items first when the spec enqueues with priority") {
        val journal = FakeQueueJournal()
        val low = Suspendo.enqueue(journal, "prio", "low").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val high = Suspendo.enqueue(journal, "prio", "high", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()

        val seen = mutableListOf<String>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("prio", maxConcurrency = 1) { payload ->
                    seen.add(payload)
                },
            ),
        )
        val claimed = poller.pollOnce()
        claimed.map { it.itemId } shouldBe listOf(high.itemId, low.itemId)
        seen shouldBe listOf("high", "low")
    }

    test("failed consumer workflow marks queue item FAILED and propagates the exception") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "bad").shouldBeInstanceOf<EnqueueResult.Accepted>()

        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) {
                    error("boom")
                },
            ),
        )

        shouldThrow<IllegalStateException> { poller.pollOnce() }
        journal.listQueueItems("jobs", QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
    }

    test("Suspendo.enqueue validates blank queueName and blank deduplicationKey") {
        val journal = FakeQueueJournal()
        shouldThrow<IllegalArgumentException> { Suspendo.enqueue(journal, "  ", "x") }
        shouldThrow<IllegalArgumentException> { Suspendo.enqueue(journal, "q", "x", deduplicationKey = " ") }
    }

    test("QueueSpec validates negative maxFailures and negative retryDelay") {
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = -1) {}
        }
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("jobs", maxConcurrency = 1, retryDelay = Duration.ofMillis(-5)) {}
        }
    }

    test("QueuePoller validates blank workerId, non-positive leaseDuration, and non-positive scanInterval") {
        val journal = FakeQueueJournal()
        val spec = QueueSpec<String>("jobs", maxConcurrency = 1) { }
        shouldThrow<IllegalArgumentException> {
            QueuePoller(journal, listOf(spec), workerId = "  ")
        }
        shouldThrow<IllegalArgumentException> {
            QueuePoller(journal, listOf(spec), leaseDuration = Duration.ZERO)
        }
        shouldThrow<IllegalArgumentException> {
            QueuePoller(journal, listOf(spec), leaseDuration = Duration.ofMillis(-1))
        }
        shouldThrow<IllegalArgumentException> {
            QueuePoller(journal, listOf(spec), scanInterval = Duration.ZERO)
        }
        shouldThrow<IllegalArgumentException> {
            QueuePoller(journal, listOf(spec), scanInterval = Duration.ofMillis(-2))
        }
    }

    test("start runs the scan loop until cancelled: enqueued items are consumed without manual polls") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "loop", "a").shouldBeInstanceOf<EnqueueResult.Accepted>()

        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("loop", maxConcurrency = 1) { payload ->
                    step("handle") { payload }
                },
            ),
            scanInterval = Duration.ofMillis(20),
        )
        val scope = CoroutineScope(Dispatchers.Default)
        val job = poller.start(scope)
        try {
            withTimeout(5_000) {
                while (journal.listQueueItems("loop", QueueItemStatus.COMPLETED).isEmpty()) {
                    delay(10)
                }
            }
            journal.listQueueItems("loop", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
        } finally {
            job.cancel()
            job.join()
        }
    }

    test("failure policy retries a failed item up to maxFailures then dead-letters it") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()

        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 2, retryDelay = Duration.ZERO) {
                    error("boom")
                },
            ),
        )

        // execution 1 fails -> retried (attempts=1); execution 2 fails -> retried (attempts=2);
        // execution 3 fails -> cap exceeded -> terminal DEAD
        repeat(2) { attempt ->
            shouldThrow<IllegalStateException> { poller.pollOnce() }
            journal.listQueueItems("jobs", QueueItemStatus.PENDING).single().attempts shouldBe attempt + 1
        }
        shouldThrow<IllegalStateException> { poller.pollOnce() }
        val dead = journal.listQueueItems("jobs", QueueItemStatus.DEAD).single()
        dead.itemId shouldBe r1.itemId
        dead.workflowId shouldBe r1.workflowId
        dead.attempts shouldBe 2
        journal.queueDepth("jobs") shouldBe 0L
    }

    test("a retried item does not jump the queue ahead of older pending items") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val r2 = Suspendo.enqueue(journal, "jobs", "healthy").shouldBeInstanceOf<EnqueueResult.Accepted>()

        val seen = mutableListOf<String>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) { payload ->
                    seen.add(payload)
                    if (payload == "flaky") error("boom")
                },
            ),
        )

        // scan 1: item r1 claimed, fails, re-queued -> the failure aborts the scan
        shouldThrow<IllegalStateException> { poller.pollOnce() }
        seen shouldBe listOf("flaky")

        // scan 2: r2 (enqueued before r1's failure) drains first, then r1's retry fails
        // again and exceeds maxFailures=1 -> terminal DEAD; the failure aborts the scan
        shouldThrow<IllegalStateException> { poller.pollOnce() }
        seen shouldBe listOf("flaky", "healthy", "flaky")

        // scan 3: r1 is DEAD (never claimed again), r2 is COMPLETED — nothing claimable
        poller.pollOnce() shouldBe emptyList()
        seen shouldBe listOf("flaky", "healthy", "flaky")
        journal.listQueueItems("jobs", QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r2.itemId)
    }

    test("a retried item resumes the same journaled workflow, skipping completed steps") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "order-7").shouldBeInstanceOf<EnqueueResult.Accepted>()

        var stepARuns = 0
        var stepBRuns = 0
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 3, retryDelay = Duration.ZERO) { payload ->
                    step("a") {
                        stepARuns++
                        payload.uppercase()
                    }
                    step("b") {
                        stepBRuns++
                        if (stepBRuns == 1) error("boom on first execution")
                        "b-done"
                    }
                },
            ),
        )

        // execution 1: step a completes (journaled), step b fails -> item retried
        shouldThrow<IllegalStateException> { poller.pollOnce() }
        stepARuns shouldBe 1
        stepBRuns shouldBe 1

        // execution 2: SAME workflow id -> step a is skipped from the journal, step b re-runs
        poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)
        val completed = journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).single()
        completed.itemId shouldBe r1.itemId
        completed.workflowId shouldBe r1.workflowId
        completed.attempts shouldBe 1
        stepARuns shouldBe 1
        stepBRuns shouldBe 2
        journal.lookup(StepRef(r1.workflowId, "a")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "ORDER-7"
    }
})
