package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.micrometer.SuspendoMetrics
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoRetentionPruner
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import java.time.Duration
import java.util.function.Supplier
import kotlin.time.Duration.Companion.seconds

private val RETENTION: Duration = Duration.ofHours(1)
private const val RETENTION_MILLIS = "3600000"

/**
 * The `suspendo.retention.*` autoconfiguration (issue #120, D20): the pruner
 * bean backs off unless `suspendo.retention.enabled=true` (nothing scheduled by
 * default), the hosted loop drains a backlog against the controllable testkit
 * journal, invalid configuration fails fast at startup, an explicit pruner bean
 * wins, and the metrics autoconfiguration binds the retention meters and wires
 * the `suspendo.retention.pruned` counter into the loop.
 */
class SuspendoRetentionAutoConfigurationSpec : FunSpec({

    val runner = ApplicationContextRunner().withConfiguration(
        AutoConfigurations.of(SuspendoAutoConfiguration::class.java, SuspendoMetricsAutoConfiguration::class.java),
    )

    /** Two completed runs whose headers the journal clock has aged past [RETENTION]. */
    fun seedPrunableRuns(journal: InMemoryJournal, clock: VirtualClock) {
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("2"))
            journal.markWorkflowCompleted(WorkflowId("wf-1"))
            journal.markWorkflowCompleted(WorkflowId("wf-2"))
            clock.advanceBy(Duration.ofHours(2))
        }
    }

    test("property absent or enabled=false — no pruner bean, nothing scheduled") {
        val journal = InMemoryJournal()
        runner.withBean("journal", Journal::class.java, Supplier { journal }).run { ctx ->
            ctx.containsBean("suspendoRetentionPruner") shouldBe false
            ctx.getBean(SuspendoLifecycle::class.java).isRunning() shouldBe true
        }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues("suspendo.retention.enabled=false")
            .run { ctx -> ctx.containsBean("suspendoRetentionPruner") shouldBe false }
    }

    test("the retention enabled flag binds through the configuration-properties bean") {
        // the `suspendo.retention.enabled` conditional reads the environment; this
        // pins the bound `SuspendoProperties.Retention.enabled` value itself
        val journal = InMemoryJournal()
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
            )
            .run { ctx -> ctx.getBean(SuspendoProperties::class.java).retention.enabled shouldBe true }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .run { ctx -> ctx.getBean(SuspendoProperties::class.java).retention.enabled shouldBe false }
    }

    test("suspendo.retention.enabled=true schedules the pruner and the loop drains a backlog") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
                "suspendo.retention.prune-interval-millis=50",
                "suspendo.retention.batch-size=1", // two bounded batches: 1 + 1
            )
            .run { ctx ->
                ctx.containsBean("suspendoRetentionPruner") shouldBe true
                ctx.getBean(SuspendoRetentionPruner::class.java).retention shouldBe RETENTION
                runBlocking {
                    withTimeout(10.seconds) {
                        while (journal.countPrunable(RETENTION) > 0) delay(20)
                    }
                }
                runBlocking { journal.countPrunable(RETENTION) } shouldBe 0 // the hosted loop did the pruning
            }
    }

    test("enabled without retention-millis fails fast (D20: no default retention)") {
        val journal = InMemoryJournal()
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues("suspendo.retention.enabled=true")
            .run { ctx ->
                val failure = generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                failure.shouldBeInstanceOf<IllegalStateException>()
                failure.message shouldContain "suspendo.retention.retention-millis"
                failure.message shouldContain "no default retention"
            }
    }

    test("enabled with a journal without RetentionOps fails fast") {
        val journal = FakeJournal()
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues("suspendo.retention.enabled=true", "suspendo.retention.retention-millis=$RETENTION_MILLIS")
            .run { ctx ->
                val failure = generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                failure.shouldBeInstanceOf<IllegalStateException>()
                failure.message shouldContain "RetentionOps"
            }
    }

    test("enabled with non-positive retention-millis, batch-size, or prune-interval-millis fails fast") {
        val journal = InMemoryJournal()
        listOf(
            "suspendo.retention.retention-millis=0",
            "suspendo.retention.retention-millis=-1",
        ).forEach { retentionProperty ->
            runner.withBean("journal", Journal::class.java, Supplier { journal })
                .withPropertyValues("suspendo.retention.enabled=true", retentionProperty)
                .run { ctx ->
                    generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                        .shouldBeInstanceOf<IllegalArgumentException>()
                }
        }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
                "suspendo.retention.batch-size=0",
            )
            .run { ctx ->
                generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                    .shouldBeInstanceOf<IllegalArgumentException>()
            }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
                "suspendo.retention.prune-interval-millis=0",
            )
            .run { ctx ->
                generateSequence(checkNotNull(ctx.startupFailure)) { it.cause }.last()
                    .shouldBeInstanceOf<IllegalArgumentException>()
            }
    }

    test("an explicit SuspendoRetentionPruner bean wins over the autoconfigured one") {
        val journal = InMemoryJournal()
        val custom = SuspendoRetentionPruner(journal, retention = RETENTION)
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("suspendoRetentionPruner", SuspendoRetentionPruner::class.java, Supplier { custom })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
            )
            .run { ctx -> ctx.getBean(SuspendoRetentionPruner::class.java) shouldBeSameInstanceAs custom }
    }

    test("with metrics enabled the retention meters bind and the loop increments the pruned counter") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)
        val registry = SimpleMeterRegistry()
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues(
                "suspendo.metrics.enabled=true",
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
                "suspendo.retention.prune-interval-millis=50",
            )
            .run { ctx ->
                ctx.containsBean("suspendoRetentionMetrics") shouldBe true
                runBlocking {
                    withTimeout(10.seconds) {
                        // wait for the counter, not for the empty journal: the
                        // pruner invokes its listeners after `Suspendo.prune`
                        // returns, so the journal can already be empty while
                        // the counter is not yet incremented
                        while (
                            registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
                                .tag(SuspendoMetrics.TABLE_TAG, "runs").counter().count() < 2.0
                        ) {
                            delay(20)
                        }
                    }
                }
                // the gauge counts with the pruner's configured retention — the backlog is drained
                registry.get(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE).gauge().value() shouldBe 0.0
                // the loop reported its prune through the wired SuspendoPruneListener
                registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
                    .tag(SuspendoMetrics.TABLE_TAG, "runs").counter().count() shouldBe 2.0
                registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
                    .tag(SuspendoMetrics.TABLE_TAG, "steps").counter().count() shouldBe 2.0
                // the events series (#222) rides along on every prune; these runs published none
                registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
                    .tag(SuspendoMetrics.TABLE_TAG, "events").counter().count() shouldBe 0.0
            }
    }

    test("retention meters back off when metrics or retention is not opted in") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { registry })
            .withPropertyValues("suspendo.metrics.enabled=true") // retention disabled
            .run { ctx ->
                ctx.containsBean("suspendoRetentionMetrics") shouldBe false
                registry.meters.none { it.id.name == SuspendoMetrics.RETENTION_PRUNABLE_GAUGE } shouldBe true
                registry.meters.none { it.id.name == SuspendoMetrics.RETENTION_PRUNED_COUNTER } shouldBe true
            }
        runner.withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("meterRegistry", MeterRegistry::class.java, Supplier { SimpleMeterRegistry() })
            .withPropertyValues(
                "suspendo.retention.enabled=true",
                "suspendo.retention.retention-millis=$RETENTION_MILLIS",
            ) // metrics disabled
            .run { ctx -> ctx.containsBean("suspendoRetentionPruneListener") shouldBe false }
    }
})
