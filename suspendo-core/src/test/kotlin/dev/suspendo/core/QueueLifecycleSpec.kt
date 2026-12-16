package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.time.Duration

/**
 * The queue lifecycle matrix at the [QueuePoller] invocation boundary (design
 * notes, D18; issue #216): success completes the item; a real failure applies
 * the failure policy and propagates; a handler that ends in a durable wait
 * parks its item PENDING — no attempt increment, no failure-policy
 * consultation, no concurrency slot — so a second item processes in the same
 * scan and the eventual resolved replay completes everything.
 */
class QueueLifecycleSpec : FunSpec({

    test("successful queue run completes the item") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { step("handle") { it } },
            ),
        )

        poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.RUNNING).shouldBeEmpty()
    }

    test("failed queue run marks the item FAILED and propagates") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "bad").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(QueueSpec<String>("jobs", maxConcurrency = 1) { error("boom") }),
        )

        shouldThrow<IllegalStateException> { poller.pollOnce() }
        journal.listQueueItems("jobs", QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.RUNNING).shouldBeEmpty()
    }

    test("yield parks the item PENDING with the attempt budget untouched") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) {
                    step("before-wait") { "started" }
                    delayUntil("wait", Duration.ofSeconds(30))
                },
            ),
        )

        // The yield branch returns normally — a parked run is not a failed run.
        poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)

        val parked = journal.listQueueItems("jobs", QueueItemStatus.PENDING).single()
        parked.itemId shouldBe r1.itemId
        parked.attempts shouldBe 0
        journal.listQueueItems("jobs", QueueItemStatus.RUNNING).shouldBeEmpty()
    }

    test("maxConcurrency=1 with one yielding item: the second item processes in the same scan") {
        val journal = FakeQueueJournal()
        val waiter = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val plain = Suspendo.enqueue(journal, "jobs", "plain").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { payload ->
                    if (payload == "waiter") {
                        step("before-wait") { "started" }
                        delayUntil("wait", Duration.ofSeconds(30))
                    } else {
                        step("handle") { payload }
                    }
                },
            ),
        )

        poller.pollOnce().map { it.itemId } shouldBe listOf(waiter.itemId, plain.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(waiter.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(plain.itemId)
    }

    test("a durable wait never consults the failure policy: maxFailures=0 parks, never fails") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 0) {
                    delayUntil("wait", Duration.ofSeconds(30))
                },
            ),
        )

        poller.pollOnce()
        poller.pollOnce()

        journal.listQueueItems("jobs", QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)
        journal.listQueueItems("jobs", QueueItemStatus.FAILED).shouldBeEmpty()
        journal.listQueueItems("jobs", QueueItemStatus.DEAD).shouldBeEmpty()
        journal.getQueueItem(r1.itemId).shouldNotBeNull().attempts shouldBe 0
    }

    test("success finalizes the header COMPLETED — stepped and step-less handlers alike") {
        val stepped = FakeQueueJournal()
        val steppedItem = Suspendo.enqueue(stepped, "jobs", "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val steppedPoller = QueuePoller(
            journal = stepped,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { step("handle") { it } },
            ),
        )

        steppedPoller.pollOnce()
        stepped.headers[steppedItem.workflowId] shouldBe StepStatus.COMPLETED

        val stepLess = FakeQueueJournal()
        val stepLessItem = Suspendo.enqueue(stepLess, "bare", "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val stepLessPoller = QueuePoller(
            journal = stepLess,
            queues = listOf(QueueSpec<String>("bare", maxConcurrency = 1) { /* no journaled steps */ }),
        )

        stepLessPoller.pollOnce()
        // The unconditional boundary write creates the header (issue #60 semantics) —
        // a step-less queue run is still a finished, retention-prunable run.
        stepLess.headers[stepLessItem.workflowId] shouldBe StepStatus.COMPLETED
    }

    test("failure finalizes the header FAILED on every failure-policy branch") {
        val plain = FakeQueueJournal()
        val plainItem = Suspendo.enqueue(plain, "jobs", "bad").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val plainPoller = QueuePoller(
            journal = plain,
            queues = listOf(QueueSpec<String>("jobs", maxConcurrency = 1) { error("boom") }),
        )
        shouldThrow<IllegalStateException> { plainPoller.pollOnce() }
        plain.headers[plainItem.workflowId] shouldBe StepStatus.FAILED

        val capped = FakeQueueJournal()
        val cappedItem = Suspendo.enqueue(capped, "jobs", "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val cappedPoller = QueuePoller(
            journal = capped,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 2, retryDelay = Duration.ZERO) {
                    error("boom")
                },
            ),
        )
        // The capped-retry branch parks the item PENDING for another attempt, but the
        // header still records the FAILED verdict of this execution (issue #216).
        shouldThrow<IllegalStateException> { cappedPoller.pollOnce() }
        capped.listQueueItems("jobs", QueueItemStatus.PENDING).single().itemId shouldBe cappedItem.itemId
        capped.headers[cappedItem.workflowId] shouldBe StepStatus.FAILED

        val dead = FakeQueueJournal()
        val deadItem = Suspendo.enqueue(dead, "jobs", "doomed").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val deadPoller = QueuePoller(
            journal = dead,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) {
                    error("boom")
                },
            ),
        )
        shouldThrow<IllegalStateException> { deadPoller.pollOnce() }
        shouldThrow<IllegalStateException> { deadPoller.pollOnce() }
        dead.listQueueItems("jobs", QueueItemStatus.DEAD).single().itemId shouldBe deadItem.itemId
        dead.headers[deadItem.workflowId] shouldBe StepStatus.FAILED
    }

    test("yield finalizes nothing: the parked run's header stays RUNNING") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) {
                    step("before-wait") { "started" }
                    delayUntil("wait", Duration.ofSeconds(30))
                },
            ),
        )

        poller.pollOnce()

        // The first step's markRunning created the header RUNNING; the boundary
        // never touches it on a yield — a parked run is not terminal (issue #216).
        journal.headers[r1.workflowId] shouldBe StepStatus.RUNNING
    }

    test("a yielded run whose wait resolves completes item and header together") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1, yieldRetryDelay = Duration.ofMillis(20)) {
                    step("before-wait") { "started" }
                    delayUntil("wait", Duration.ofMillis(10))
                    step("after-wait") { "done" }
                },
            ),
        )

        // The handler yields at the timer; the item parks on the 20 ms cadence.
        poller.pollOnce()
        journal.listQueueItems("jobs", QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)
        journal.headers[r1.workflowId] shouldBe StepStatus.RUNNING

        // The replay that runs past the (already fired) timer closes both together.
        withTimeout(5_000) {
            while (journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).isEmpty()) {
                poller.pollOnce()
                delay(10)
            }
        }
        journal.headers[r1.workflowId] shouldBe StepStatus.COMPLETED
        journal.lookup(StepRef(r1.workflowId, "after-wait")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "done"
    }

    test("a parked item re-claims only after yieldRetryDelay, with the budget untouched") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 4, yieldRetryDelay = Duration.ofMillis(400)) {
                    delayUntil("wait", Duration.ofSeconds(30))
                },
            ),
        )

        poller.pollOnce()
        journal.listQueueItems("jobs", QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

        // Well inside the 400 ms cadence: gated — the parked item is not claimable.
        journal.claimNextItem("jobs", maxConcurrency = 4, workerId = "w", leaseDuration = Duration.ofSeconds(30))
            .shouldBeNull()

        // Past the cadence: claimable, attempts untouched (the sanctioned bounded wait).
        var reclaimed: QueueItemRecord? = null
        withTimeout(5_000) {
            while (reclaimed == null) {
                reclaimed = journal.claimNextItem(
                    "jobs",
                    maxConcurrency = 4,
                    workerId = "w",
                    leaseDuration = Duration.ofSeconds(30),
                )
                if (reclaimed == null) delay(10)
            }
        }
        reclaimed.shouldNotBeNull()
        reclaimed.itemId shouldBe r1.itemId
        reclaimed.attempts shouldBe 0
    }

    test("QueueSpec validates a zero or negative yieldRetryDelay") {
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("jobs", maxConcurrency = 1, yieldRetryDelay = Duration.ZERO) {}
        }
        shouldThrow<IllegalArgumentException> {
            QueueSpec<String>("jobs", maxConcurrency = 1, yieldRetryDelay = Duration.ofMillis(-1)) {}
        }
    }

    test("queueItemIdFromWorkflowId parses the documented id format from the end") {
        queueItemIdFromWorkflowId(queueWorkflowId("emails", QueueItemId(42)))
            .shouldNotBeNull().value shouldBe 42L
        // Queue names may contain colons: everything after the last colon is the item id.
        queueItemIdFromWorkflowId(WorkflowId("queue:ns:emails:7"))
            .shouldNotBeNull().value shouldBe 7L
        queueItemIdFromWorkflowId(WorkflowId("queue:emails:999"))
            .shouldNotBeNull().value shouldBe 999L

        queueItemIdFromWorkflowId(WorkflowId("schedule:nightly:123")).shouldBeNull()
        queueItemIdFromWorkflowId(WorkflowId("queue:emails:notanumber")).shouldBeNull()
        queueItemIdFromWorkflowId(WorkflowId("queue:emails:0")).shouldBeNull()
        queueItemIdFromWorkflowId(WorkflowId("queue:plain")).shouldBeNull()
        queueItemIdFromWorkflowId(WorkflowId("order-9")).shouldBeNull()
    }
})
