package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.micrometer.SuspendoJournalMetrics
import dev.suspendo.micrometer.SuspendoMetrics
import dev.suspendo.spring.SuspendoLifecycle
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import java.util.function.Supplier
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
                registry.meters.shouldHaveSize(StepStatus.entries.size)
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
                generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last().shouldBeInstanceOf<IllegalArgumentException>()
                failedRegistry.meters.shouldHaveSize(0)
            }
    }
})
