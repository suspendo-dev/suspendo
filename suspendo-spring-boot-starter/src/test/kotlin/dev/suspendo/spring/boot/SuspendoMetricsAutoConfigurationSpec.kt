package dev.suspendo.spring.boot

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.micrometer.SuspendoJournalMetrics
import dev.suspendo.micrometer.SuspendoMetrics
import dev.suspendo.micrometer.SuspendoStepDurationMetrics
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoQueueSpecs
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner

private class CountingJournal(private val counts: Map<StepStatus, Int>) : FakeJournal(), StepStatusCounts {
    override suspend fun statusCounts(): Map<StepStatus, Int> = counts
}

class SuspendoMetricsAutoConfigurationSpec : FunSpec({

    val runner = ApplicationContextRunner().withConfiguration(
        AutoConfigurations.of(SuspendoAutoConfiguration::class.java, SuspendoMetricsAutoConfiguration::class.java),
    )
    // The metrics-only runner creates no poller beans, so the queue-gauge tests
    // observe deterministic counts (nothing consumes the enqueued items).
    val metricsOnlyRunner = ApplicationContextRunner().withConfiguration(
        AutoConfigurations.of(SuspendoMetricsAutoConfiguration::class.java),
    )
    val capable: Supplier<Journal> = Supplier { CountingJournal(mapOf(StepStatus.RUNNING to 1, StepStatus.COMPLETED to 4)) }

    test("metrics auto-binding is disabled by default") {
        val registry = SimpleMeterRegistry()
        runner.withBean("journal", Journal::class.java, capable)
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .run { ctx ->
                ctx.getBean(SuspendoProperties::class.java).metrics.enabled shouldBe false
                ctx.containsBean("suspendoJournalMetrics") shouldBe false
                registry.meters.shouldHaveSize(0)
            }
    }

    test("suspendo.metrics.enabled=true binds suspendo.journal.steps gauges to MeterRegistry") {
        val registry = SimpleMeterRegistry()
        runner.withBean("journal", Journal::class.java, capable)
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                ctx.getBean(SuspendoProperties::class.java).metrics.enabled shouldBe true
                ctx.containsBean("suspendoJournalMetrics") shouldBe true
                // +1: the event-fed suspendo.step.duration timer binds alongside (issue #288)
                registry.meters.shouldHaveSize(StepStatus.entries.size + 1)
                registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE).tag(SuspendoMetrics.STATUS_TAG, "RUNNING").gauge().value() shouldBe 1.0
                registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE).tag(SuspendoMetrics.STATUS_TAG, "COMPLETED").gauge().value() shouldBe 4.0
                registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE).tag(SuspendoMetrics.STATUS_TAG, "FAILED").gauge().value() shouldBe 0.0
            }
    }

    test("backs off cleanly without MeterRegistry or when micrometer is absent from classpath") {
        runner.withBean("journal", Journal::class.java, capable).withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx -> ctx.containsBean("suspendoJournalMetrics") shouldBe false }
        runner.withClassLoader(FilteredClassLoader("io.micrometer", "dev.suspendo.micrometer"))
            .withBean("journal", Journal::class.java, Supplier { FakeJournal() })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                ctx.startupFailure shouldBe null
                ctx.getBean(SuspendoLifecycle::class.java).isRunning() shouldBe true
                ctx.containsBean("suspendoJournalMetrics") shouldBe false
            }
    }

    test("explicit SuspendoJournalMetrics bean wins and incapable journal fails fast when enabled") {
        val journal = CountingJournal(mapOf(StepStatus.FAILED to 2))
        val registry = SimpleMeterRegistry()
        val custom: Supplier<SuspendoJournalMetrics> = Supplier { SuspendoJournalMetrics(journal, Tags.of("journal", "custom")) }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withBean("suspendoJournalMetrics", SuspendoJournalMetrics::class.java, custom)
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run {
                registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
                    .tag("journal", "custom").tag(SuspendoMetrics.STATUS_TAG, "FAILED").gauge().value() shouldBe 2.0
            }

        val failedRegistry = SimpleMeterRegistry()
        runner.withBean("journal", Journal::class.java, Supplier { FakeJournal() })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { failedRegistry })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last().shouldBeInstanceOf<UnsupportedOperationException>()
                failedRegistry.meters.shouldHaveSize(0)
            }
    }

    test("suspendo.metrics.enabled=true with a SuspendoQueueSpecs bean binds per-queue gauges (issue #123)") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        val specs: Supplier<SuspendoQueueSpecs> =
            Supplier { SuspendoQueueSpecs(listOf(QueueSpec<String>(name = "orders", maxConcurrency = 2) { })) }
        metricsOnlyRunner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withBean("suspendoQueueSpecs", SuspendoQueueSpecs::class.java, specs)
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                ctx.containsBean("suspendoQueueMetrics") shouldBe true
                // gauges are pull-based: enqueue after binding, then scrape
                repeat(2) { runBlocking { journal.enqueue("orders", null, null) } }
                runBlocking {
                    val dead = journal.enqueue("orders", null, null).shouldBeInstanceOf<EnqueueResult.Accepted>()
                    journal.deadLetterItem(dead.itemId)
                }
                // +3: two queue gauges + the event-fed step-duration timer (issue #288)
                registry.meters.shouldHaveSize(StepStatus.entries.size + 3)
                registry.get(SuspendoMetrics.QUEUE_DEPTH_GAUGE).tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value() shouldBe 2.0
                registry.get(SuspendoMetrics.QUEUE_DEAD_GAUGE).tag(SuspendoMetrics.QUEUE_TAG, "orders").gauge().value() shouldBe 1.0
            }
    }

    test("no SuspendoQueueSpecs bean — the queue gauges back off and startup stays clean") {
        val registry = SimpleMeterRegistry()
        metricsOnlyRunner.withBean("journal", Journal::class.java, capable)
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                ctx.containsBean("suspendoQueueMetrics") shouldBe false
                // +1: the event-fed suspendo.step.duration timer binds alongside (issue #288)
                registry.meters.shouldHaveSize(StepStatus.entries.size + 1)
                registry.meters.none { it.id.name == SuspendoMetrics.QUEUE_DEPTH_GAUGE } shouldBe true
            }
    }

    test("queue gauges fail fast when the journal lacks QueueJournal and specs are declared") {
        val registry = SimpleMeterRegistry()
        metricsOnlyRunner.withBean("journal", Journal::class.java, capable)
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withBean("suspendoQueueSpecs", SuspendoQueueSpecs::class.java, Supplier { SuspendoQueueSpecs(emptyList()) })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                    .shouldBeInstanceOf<UnsupportedOperationException>()
                registry.meters.shouldHaveSize(0)
            }
    }

    test("suspendo.metrics.enabled=true binds the suspendo.step.duration timer; the host feeds it at its call sites (issue #288)") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        metricsOnlyRunner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues("suspendo.metrics.enabled=true")
            .run { ctx ->
                ctx.containsBean("suspendoStepDurationMetrics") shouldBe true
                val metrics = ctx.getBean(SuspendoStepDurationMetrics::class.java)
                // the timer is event-fed: binding registers it at zero, the host's
                // own Suspendo.workflow call sites pass the bean's hook through
                registry.get(SuspendoMetrics.STEP_DURATION_TIMER).timer().count() shouldBe 0.0
                runBlocking {
                    Suspendo.workflow(WorkflowId("wf-boot-step-duration"), journal, onStepCompleted = metrics::onStepCompleted) {
                        step("receipt") { "ok" }
                    }
                }
                registry.get(SuspendoMetrics.STEP_DURATION_TIMER).timer().count() shouldBe 1.0
            }
    }
})
