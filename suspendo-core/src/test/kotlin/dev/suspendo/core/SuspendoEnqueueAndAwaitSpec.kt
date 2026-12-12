package dev.suspendo.core

import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant

@Serializable
private data class OrderReceipt(val orderId: String, val total: Int)

/**
 * Unit tests for [Suspendo.enqueueAndAwait] / [Suspendo.enqueueAndAwaitOrNull]
 * (design notes, D18; issue #108): poll-on-item-state mechanics, typed terminal
 * failures, result-step decoding, dedup composition, and clock-gated timeouts —
 * all deterministic through the injected [Clock] and delay functor, no sleeps.
 */
class SuspendoEnqueueAndAwaitSpec : FunSpec({

    test("enqueueAndAwait and enqueueAndAwaitOrNull fail fast on a journal without QueueJournal") {
        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null
            override suspend fun markRunning(ref: StepRef) = Unit
            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }
        shouldThrow<UnsupportedOperationException> {
            Suspendo.enqueueAndAwait<String, Unit>(bareJournal, "emails", "x")
        }
        shouldThrow<UnsupportedOperationException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(bareJournal, "emails", "x", timeout = Duration.ofSeconds(1))
        }
    }

    test("arguments are validated: blank names, non-positive pollInterval, negative timeout, R != Unit without resultStepName") {
        val journal = FakeQueueJournal()
        shouldThrow<IllegalArgumentException> { Suspendo.enqueueAndAwait<String, Unit>(journal, "  ", "x") }
        shouldThrow<IllegalArgumentException> { Suspendo.enqueueAndAwait<String, Unit>(journal, "q", "x", deduplicationKey = " ") }
        shouldThrow<IllegalArgumentException> { Suspendo.enqueueAndAwait<String, Unit>(journal, "q", "x", resultStepName = " ") }
        shouldThrow<IllegalArgumentException> {
            Suspendo.enqueueAndAwait<String, Unit>(journal, "q", "x", pollInterval = Duration.ZERO)
        }
        shouldThrow<IllegalArgumentException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(journal, "q", "x", timeout = Duration.ofMillis(-1))
        }
        shouldThrow<IllegalArgumentException> { Suspendo.enqueueAndAwait<String, String>(journal, "q", "x") }
    }

    test("await-knob validation happens before the enqueue side effect (issue #243 finding 5)") {
        val journal = FakeQueueJournal()

        shouldThrow<IllegalArgumentException> {
            Suspendo.enqueueAndAwait<String, Unit>(journal, "orders", "x", resultStepName = " ")
        }
        journal.listQueueItems("orders") shouldBe emptyList()

        shouldThrow<IllegalArgumentException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(journal, "orders", "x", timeout = Duration.ofMillis(-1))
        }
        journal.listQueueItems("orders") shouldBe emptyList()

        shouldThrow<IllegalArgumentException> {
            Suspendo.enqueueAndAwait<String, Unit>(journal, "orders", "x", pollInterval = Duration.ZERO)
        }
        journal.listQueueItems("orders") shouldBe emptyList()
    }

    test("COMPLETED item resolves immediately with the decoded result step payload (dedup composes)") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "orders", "p-1", deduplicationKey = "order-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.complete(StepRef(first.workflowId, "result"), StepOutcome.Completed("""{"orderId":"o-9","total":42}"""))
        journal.completeItem(first.itemId)

        var ticks = 0
        val receipt = Suspendo.enqueueAndAwait(
            journal, "orders", "duplicate-payload", serializer<String>(),
            resultStepName = "result",
            resultSerializer = serializer<OrderReceipt>(),
            deduplicationKey = "order-1",
            pollInterval = Duration.ofMillis(10),
            delay = { ticks++ },
        )

        receipt shouldBe OrderReceipt("o-9", 42)
        ticks shouldBe 0 // resolved from the already-terminal item on the first poll
    }

    test("an item completing during the wait resolves on a later poll") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "orders", "p-1", deduplicationKey = "order-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()

        var ticks = 0
        val receipt = Suspendo.enqueueAndAwait(
            journal, "orders", "duplicate-payload", serializer<String>(),
            resultStepName = "result",
            resultSerializer = serializer<OrderReceipt>(),
            deduplicationKey = "order-1",
            pollInterval = Duration.ofMillis(10),
            delay = {
                ticks++
                journal.complete(StepRef(first.workflowId, "result"), StepOutcome.Completed("""{"orderId":"o-9","total":42}"""))
                journal.completeItem(first.itemId)
            },
        )

        receipt shouldBe OrderReceipt("o-9", 42)
        ticks shouldBe 1 // one wait tick, resolved on the second poll
    }

    test("resultless await (R = Unit, no resultStepName) returns Unit on COMPLETED") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "emails", "p-1", deduplicationKey = "mail-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.completeItem(first.itemId)

        val result: Unit? = Suspendo.enqueueAndAwait<String, Unit>(journal, "emails", "p-2", deduplicationKey = "mail-1")

        result shouldBe Unit
    }

    test("a result step completed without a payload decodes to null") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "jobs", "p-1", deduplicationKey = "job-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.complete(StepRef(first.workflowId, "result"), StepOutcome.Completed(null))
        journal.completeItem(first.itemId)

        val result = Suspendo.enqueueAndAwait<String, String>(
            journal, "jobs", "p-2", resultStepName = "result", deduplicationKey = "job-1",
        )

        result.shouldBeNull()
    }

    test("a COMPLETED item whose result step was never journalled fails fast with IllegalStateException") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "jobs", "p-1", deduplicationKey = "job-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.completeItem(first.itemId)

        shouldThrow<IllegalStateException> {
            Suspendo.enqueueAndAwait<String, String>(
                journal, "jobs", "p-2", resultStepName = "wrong-name", deduplicationKey = "job-1",
            )
        }
    }

    test("FAILED item (no failure policy) surfaces as QueueItemFailedException with status FAILED") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "jobs", "p-1", deduplicationKey = "job-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.failItem(first.itemId)

        val thrown = shouldThrow<QueueItemFailedException> {
            Suspendo.enqueueAndAwait<String, Unit>(journal, "jobs", "p-2", deduplicationKey = "job-1")
        }

        thrown.itemId shouldBe first.itemId
        thrown.workflowId shouldBe first.workflowId
        thrown.status shouldBe QueueItemStatus.FAILED
        thrown.attempts shouldBe 0
    }

    test("DEAD item surfaces as QueueItemFailedException with status DEAD, also through the OrNull variant") {
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "jobs", "p-1", deduplicationKey = "job-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.deadLetterItem(first.itemId)

        val thrown = shouldThrow<QueueItemFailedException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(
                journal, "jobs", "p-2", timeout = Duration.ofSeconds(5), deduplicationKey = "job-1",
            )
        }

        thrown.itemId shouldBe first.itemId
        thrown.status shouldBe QueueItemStatus.DEAD
        thrown.attempts shouldBe 0
    }

    test("a refused enqueue raises QueueItemRefusedException immediately, also through the OrNull variant (D22)") {
        val journal = FakeQueueJournal()
        Suspendo.enqueue(journal, "jobs", "fills-the-queue", maxDepth = 1L)
            .shouldBeInstanceOf<EnqueueResult.Accepted>()

        val thrown = shouldThrow<QueueItemRefusedException> {
            Suspendo.enqueueAndAwait<String, Unit>(journal, "jobs", "refused", maxDepth = 1L)
        }
        thrown.queueName shouldBe "jobs"
        thrown.maxDepth shouldBe 1L
        thrown.currentDepth shouldBe 1L

        // OrNull: a refusal is a typed failure, never the timeout null
        val thrownOrNull = shouldThrow<QueueItemRefusedException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(
                journal, "jobs", "refused-too", timeout = Duration.ofSeconds(5), maxDepth = 1L,
            )
        }
        thrownOrNull.currentDepth shouldBe 1L
    }

    test("enqueueAndAwaitOrNull returns null after the clock passes the deadline without a terminal state") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = FakeQueueJournal()
        Suspendo.enqueue(journal, "jobs", "never-claimed")
        val deadline = Instant.parse("2026-12-04T00:00:02Z")

        var ticks = 0
        val result = Suspendo.enqueueAndAwaitOrNull(
            journal, "jobs", "never-claimed-2", timeout = Duration.ofSeconds(2),
            serializer<String>(),
            resultSerializer = serializer<Unit>(),
            pollInterval = Duration.ofMillis(500),
            clock = clock,
            delay = { ticks++; clock.advanceBy(it) },
        )

        result.shouldBeNull()
        ticks shouldBe 4 // four paced polls, then the fifth read sees the deadline passed
        clock.now() shouldBe deadline
    }

    test("a terminal item beats the deadline: a COMPLETED read is never reported as a timeout") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = FakeQueueJournal()
        val first = Suspendo.enqueue(journal, "jobs", "p-1", deduplicationKey = "job-1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()
        journal.complete(
            StepRef(first.workflowId, "result"),
            StepOutcome.Completed(JsonStepCodec().encode("late-answer", serializer<String>())),
        )
        journal.completeItem(first.itemId)
        clock.advanceBy(Duration.ofHours(1)) // deadline is already far in the past

        val result = Suspendo.enqueueAndAwaitOrNull(
            journal, "jobs", "p-2", timeout = Duration.ofSeconds(2),
            serializer<String>(),
            resultStepName = "result",
            resultSerializer = serializer<String>(),
            deduplicationKey = "job-1",
            clock = clock,
            delay = { },
        )

        result shouldBe "late-answer"
    }

    test("an item pruned mid-await raises QueueItemPrunedException instead of spinning to the timeout (D20)") {
        val journal = VanishingFakeQueueJournal()
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))

        var ticks = 0
        val thrown = shouldThrow<QueueItemPrunedException> {
            Suspendo.enqueueAndAwaitOrNull(
                journal, "jobs", "p-1", timeout = Duration.ofHours(1),
                serializer<String>(),
                resultSerializer = serializer<Unit>(),
                pollInterval = Duration.ofMillis(10),
                clock = clock,
                delay = { ticks++ },
            )
        }

        // The enqueued item provably existed, so a missing row mid-await is always
        // a retention prune — typed, and raised before any timeout can elapse.
        thrown.itemId shouldBe QueueItemId(1)
        thrown.queueName shouldBe "jobs"
        ticks shouldBe 0 // vanished on the very first read: no spin, no timeout wait
    }
})

private class VanishingFakeQueueJournal : FakeQueueJournal() {
    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = null
}
