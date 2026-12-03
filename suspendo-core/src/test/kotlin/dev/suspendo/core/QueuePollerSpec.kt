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

    override suspend fun listQueueItems(queueName: String, status: QueueItemStatus?): List<QueueItemRecord> =
        items.values.filter { it.queueName == queueName && (status == null || it.status == status) }

    override suspend fun queueDepth(queueName: String): Long =
        items.values.count { it.queueName == queueName && it.status == QueueItemStatus.PENDING }.toLong()
}
