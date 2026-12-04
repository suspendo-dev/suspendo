package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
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

    test("failed consumer workflow marks queue item FAILED and propagates the exception") {
        val journal = FakeQueueJournal()
        val r1 = Suspendo.enqueue(journal, "jobs", "bad")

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
        journal.lookup(StepRef(r1.workflowId, "a")) shouldBe StepOutcome.Completed("ORDER-7")
    }
})

private class FakeQueueJournal : Journal, QueueJournal {
    private val steps = mutableMapOf<StepRef, StepOutcome>()
    private var nextId = 1L
    private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
    private val dedup = mutableMapOf<Pair<String, String>, QueueItemId>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = steps[ref]
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        steps.putIfAbsent(ref, outcome)
    }
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        steps[ref] = outcome
    }

    override suspend fun enqueue(queueName: String, payload: String?, deduplicationKey: String?): EnqueueResult {
        if (deduplicationKey != null) {
            dedup[queueName to deduplicationKey]?.let { id ->
                val existing = checkNotNull(items[id])
                return EnqueueResult.Duplicate(existing.itemId, existing.workflowId)
            }
        }
        val id = QueueItemId(nextId++)
        val wf = queueWorkflowId(queueName, id)
        items[id] = QueueItemRecord(id, queueName, deduplicationKey, wf, payload, QueueItemStatus.PENDING)
        if (deduplicationKey != null) dedup[queueName to deduplicationKey] = id
        return EnqueueResult.Accepted(id, wf)
    }

    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
    ): QueueItemRecord? {
        val active = items.values.count { it.queueName == queueName && it.status == QueueItemStatus.RUNNING }
        if (active >= maxConcurrency) return null
        val next = items.values.firstOrNull { it.queueName == queueName && it.status == QueueItemStatus.PENDING } ?: return null
        val claimed = next.copy(status = QueueItemStatus.RUNNING, leasedBy = workerId, leaseUntil = Instant.now().plus(leaseDuration))
        items[claimed.itemId] = claimed
        return claimed
    }

    override suspend fun completeItem(itemId: QueueItemId) {
        items[itemId]?.let { items[itemId] = it.copy(status = QueueItemStatus.COMPLETED, leasedBy = null, leaseUntil = null) }
    }

    override suspend fun failItem(itemId: QueueItemId) {
        items[itemId]?.let { items[itemId] = it.copy(status = QueueItemStatus.FAILED, leasedBy = null, leaseUntil = null) }
    }

    // Mirrors the real backends: the retried item re-enters PENDING at the BACK of the
    // claim order (updated_at semantics) so it never jumps ahead of older pending items.
    override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) {
        val existing = items[itemId] ?: return
        if (existing.status != QueueItemStatus.RUNNING) return
        items.remove(itemId)
        items[itemId] = existing.copy(
            status = QueueItemStatus.PENDING,
            leasedBy = null,
            leaseUntil = null,
            attempts = existing.attempts + 1,
        )
    }

    override suspend fun deadLetterItem(itemId: QueueItemId) {
        items[itemId]?.let { existing ->
            if (existing.status != QueueItemStatus.PENDING && existing.status != QueueItemStatus.RUNNING) return
            items[itemId] = existing.copy(status = QueueItemStatus.DEAD, leasedBy = null, leaseUntil = null)
        }
    }

    override suspend fun listQueueItems(queueName: String, status: QueueItemStatus?): List<QueueItemRecord> =
        items.values.filter { it.queueName == queueName && (status == null || it.status == status) }

    override suspend fun queueDepth(queueName: String): Long =
        items.values.count { it.queueName == queueName && it.status == QueueItemStatus.PENDING }.toLong()
}
