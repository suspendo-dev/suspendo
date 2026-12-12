package dev.suspendo.micrometer

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.search.MeterNotFoundException
import io.micrometer.core.instrument.binder.MeterBinder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking

/** A journal with no optional capabilities — the fail-fast case for the queue binder. */
private class BareJournal : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null

    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}

/**
 * The queue gauges (issue #123) against a [SimpleMeterRegistry] and the testkit
 * [InMemoryJournal]: gauge names, tags, and values verified against a journal
 * with known `PENDING` / `DEAD` counts, the fail-fast on a journal without the
 * `QueueJournal` capability, and the bounded tag domain (registered `QueueSpec`s
 * only, never every queue name stored in the journal).
 */
class SuspendoQueueMetricsSpec : FunSpec({

    test("both gauges are registered per declared spec and report known PENDING/DEAD counts") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        val binder: MeterBinder = SuspendoQueueMetrics(
            journal,
            listOf(
                QueueSpec<String>(name = "orders", maxConcurrency = 2) { },
                QueueSpec<String>(name = "emails", maxConcurrency = 2) { },
            ),
        )
        binder.bindTo(registry)
        binder.bindTo(registry) // idempotent

        runBlocking {
            repeat(3) { journal.enqueue("orders", null, null) }
            val dead = journal.enqueue("orders", null, null).shouldBeInstanceOf<EnqueueResult.Accepted>()
            journal.deadLetterItem(dead.itemId) // explicit operator dead-lettering (D18)
        }

        // 2 gauges x 2 declared queues; nothing for undeclared queues
        registry.meters.shouldHaveSize(4)
        fun gauge(name: String, queue: String) = registry.get(name).tag(SuspendoMetrics.QUEUE_TAG, queue).gauge()

        gauge(SuspendoMetrics.QUEUE_DEPTH_GAUGE, "orders").apply {
            value() shouldBe 3.0
            id.baseUnit shouldBe "items"
            id.description shouldBe "Number of PENDING queue items waiting in a Suspendo durable queue"
        }
        gauge(SuspendoMetrics.QUEUE_DEAD_GAUGE, "orders").apply {
            value() shouldBe 1.0
            id.baseUnit shouldBe "items"
            id.description shouldBe "Number of DEAD (dead-lettered) queue items in a Suspendo durable queue"
        }
        // declared queues without items report zeros instead of missing meters
        gauge(SuspendoMetrics.QUEUE_DEPTH_GAUGE, "emails").value() shouldBe 0.0
        gauge(SuspendoMetrics.QUEUE_DEAD_GAUGE, "emails").value() shouldBe 0.0

        // the depth gauge reports what QueueJournal.queueDepth returns (PENDING only)
        runBlocking { journal.queueDepth("orders") } shouldBe 3L
    }

    test("gauges are pull-based: dead-lettering and requeueing move the values on the next scrape") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.queueGauges(journal, listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { }), registry)

        val dead = runBlocking { journal.enqueue("orders", null, null).shouldBeInstanceOf<EnqueueResult.Accepted>() }
        fun depth() = registry.get(SuspendoMetrics.QUEUE_DEPTH_GAUGE).tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value()
        fun deadCount() = registry.get(SuspendoMetrics.QUEUE_DEAD_GAUGE).tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value()

        depth() shouldBe 1.0
        deadCount() shouldBe 0.0

        runBlocking { journal.deadLetterItem(dead.itemId) }
        depth() shouldBe 0.0
        deadCount() shouldBe 1.0

        // the issue-#122 operator lever: requeue returns the item to PENDING
        runBlocking { journal.requeueItem(dead.itemId) } shouldBe RequeueResult.REQUEUED
        depth() shouldBe 1.0
        deadCount() shouldBe 0.0
    }

    test("a journal without QueueJournal fails fast and registers nothing") {
        val registry = SimpleMeterRegistry()
        val bareJournal = BareJournal()

        val failure = shouldThrowExactly<UnsupportedOperationException> {
            SuspendoMetrics.queueGauges(bareJournal, listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { }), registry)
        }
        failure.message shouldBe
            "this journal backend (${bareJournal::class.qualifiedName}) does not implement " +
            "QueueJournal — queue gauges cannot be bound"
        registry.meters.shouldHaveSize(0)
    }

    test("tag domain is the declared QueueSpecs only — journal queues without a spec are never metered") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.queueGauges(journal, listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { }), registry)

        // the journal also holds items in a queue the host never declared
        runBlocking {
            journal.enqueue("orders", null, null)
            journal.enqueue("undeclared", null, null)
            journal.countQueueItems("undeclared", QueueItemStatus.PENDING) shouldBe 1L
        }

        registry.meters.map { it.id.getTag(SuspendoMetrics.QUEUE_TAG) }.toSet() shouldBe setOf("orders")
        shouldThrow<MeterNotFoundException> {
            registry.get(SuspendoMetrics.QUEUE_DEPTH_GAUGE).tag(SuspendoMetrics.QUEUE_TAG, "undeclared").gauge()
        }
    }

    test("extra tags isolate journals on one registry") {
        val orders = InMemoryJournal()
        val billing = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.queueGauges(
            orders,
            listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { }),
            registry,
            Tags.of("journal", "orders"),
        )
        SuspendoQueueMetrics(billing, listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { }), Tags.of("journal", "billing"))
            .bindTo(registry)

        runBlocking { orders.enqueue("orders", null, null) }
        registry.meters.shouldHaveSize(4)
        registry.get(SuspendoMetrics.QUEUE_DEPTH_GAUGE)
            .tag("journal", "orders").tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value() shouldBe 1.0
        registry.get(SuspendoMetrics.QUEUE_DEPTH_GAUGE)
            .tag("journal", "billing").tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value() shouldBe 0.0
    }
})
