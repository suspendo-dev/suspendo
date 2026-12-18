package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.micrometer.SuspendoJournalMetrics
import dev.suspendo.micrometer.SuspendoQueueMetrics
import dev.suspendo.micrometer.SuspendoRetentionMetrics
import dev.suspendo.micrometer.SuspendoStepDurationMetrics
import dev.suspendo.spring.SuspendoPruneListener
import dev.suspendo.spring.SuspendoQueueSpecs
import dev.suspendo.spring.SuspendoRetentionPruner
import io.micrometer.core.instrument.MeterRegistry
import org.springframework.beans.factory.ObjectProvider
import org.springframework.beans.factory.SmartInitializingSingleton
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

/**
 * Opt-in Spring Boot autoconfiguration for Suspendo's Micrometer gauges
 * (issue #66). Lives in its own class so [SuspendoAutoConfiguration] never
 * touches Micrometer types when `suspendo-micrometer` (`compileOnly`) is absent.
 *
 * Activates only when `suspendo-micrometer` and `micrometer-core` are on the
 * classpath, both [Journal] and [MeterRegistry] beans exist, and
 * `suspendo.metrics.enabled=true` is set (disabled by default). The queue
 * gauges (issue #123) bind in addition when the application declares a
 * [SuspendoQueueSpecs] bean — their tag domain is the registered specs. The
 * retention meters (issue #120, D20) bind in addition when the scheduled prune
 * loop is also enabled (`suspendo.retention.enabled=true`) — they need its
 * configured retention — and the [SuspendoPruneListener] wiring increments the
 * `suspendo.retention.pruned` counter from the loop's prune results. The
 * event-fed `suspendo.step.duration` histogram (issue #288) binds with the
 * rest; the host feeds it by passing the binder bean's `onStepCompleted` at
 * its own `Suspendo.workflow` call sites.
 */
// TooManyFunctions: one @Bean pair (binder + SmartInitializingSingleton
// initializer) per meter group is the autoconfiguration's shape — every
// method is one cohesive bean declaration (same rationale as
// SuspendoAutoConfiguration's suppress).
@Suppress("TooManyFunctions")
@AutoConfiguration(
    after = [SuspendoAutoConfiguration::class],
    afterName = [
        "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
    ],
)
@ConditionalOnClass(
    name = [
        "dev.suspendo.micrometer.SuspendoJournalMetrics",
        "dev.suspendo.micrometer.SuspendoQueueMetrics",
        "dev.suspendo.micrometer.SuspendoRetentionMetrics",
        "dev.suspendo.micrometer.SuspendoStepDurationMetrics",
        "io.micrometer.core.instrument.MeterRegistry",
    ],
)
@ConditionalOnBean(type = ["dev.suspendo.core.Journal", "io.micrometer.core.instrument.MeterRegistry"])
@ConditionalOnProperty(prefix = "suspendo.metrics", name = ["enabled"], havingValue = "true", matchIfMissing = false)
@EnableConfigurationProperties(SuspendoProperties::class)
public class SuspendoMetricsAutoConfiguration {

    /** Exposes `suspendo.journal.steps` gauges as a Micrometer `MeterBinder`; fails fast without `StepStatusCounts`. */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoJournalMetrics(journal: Journal): SuspendoJournalMetrics = SuspendoJournalMetrics(journal)

    /**
     * Exposes the per-queue gauges (`suspendo.queue.depth` / `suspendo.queue.dead`,
     * issue #123) as a Micrometer `MeterBinder` when the application declares a
     * [SuspendoQueueSpecs] bean; fails fast without `QueueJournal` — the same
     * capability the queue poller requires.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(SuspendoQueueSpecs::class)
    public fun suspendoQueueMetrics(
        journal: Journal,
        queues: SuspendoQueueSpecs,
    ): SuspendoQueueMetrics = SuspendoQueueMetrics(journal, queues.specs)

    /**
     * Exposes the retention meters (`suspendo.retention.prunable` gauge and the
     * table-tagged `suspendo.retention.pruned` counter, issue #120, D20) when a
     * [SuspendoRetentionPruner] bean exists — the loop's configured retention is
     * the single source of truth the gauge counts with (an explicitly declared
     * pruner bean wins, and the meters follow its retention). Fails fast without
     * `RetentionOps` — the same capability the prune loop requires.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(SuspendoRetentionPruner::class)
    public fun suspendoRetentionMetrics(
        journal: Journal,
        pruner: SuspendoRetentionPruner,
    ): SuspendoRetentionMetrics = SuspendoRetentionMetrics(journal, pruner.retention)

    /**
     * Wires the `suspendo.retention.pruned` counter into the prune loop: the
     * pruner invokes every [SuspendoPruneListener] bean after each successful
     * prune batch; this one increments the retention metrics ([SuspendoRetentionMetrics]
     * is absent when the retention meters backed off, and the listener degrades
     * to a no-op).
     */
    @Bean
    @ConditionalOnBean(SuspendoRetentionPruner::class)
    public fun suspendoRetentionPruneListener(
        retentionMetrics: ObjectProvider<SuspendoRetentionMetrics>,
    ): SuspendoPruneListener = SuspendoPruneListener { result ->
        // PIT (issue #203): the surviving null-return mutant is the listener SAM's
        // coroutine state-machine return — SuspendoRetentionPruner wraps the call
        // in runCatching and discards the result, equivalent.
        retentionMetrics.ifAvailable?.incrementPruned(result)
    }

    /**
     * Exposes the `suspendo.step.duration` histogram (issue #288) as a
     * Micrometer `MeterBinder` — event-fed, so unlike the journal-backed
     * binders it needs no journal capability and never fails fast at
     * startup. There is no auto-wiring of workflow call sites (the host owns
     * its `Suspendo.workflow` invocations): inject this bean and pass
     * `stepMetrics::onStepCompleted` at the call sites. A user-declared
     * `SuspendoStepDurationMetrics` bean wins over this one, exactly like the
     * other binders.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoStepDurationMetrics(): SuspendoStepDurationMetrics = SuspendoStepDurationMetrics()

    /** Binds [suspendoJournalMetrics] after singletons initialize (works with or without Actuator's post-processor). */
    @Bean
    public fun suspendoMetricsInitializer(
        metrics: SuspendoJournalMetrics,
        registry: MeterRegistry,
    ): SmartInitializingSingleton = SmartInitializingSingleton { metrics.bindTo(registry) }

    /** Binds [suspendoQueueMetrics] (when present) after singletons initialize. */
    @Bean
    public fun suspendoQueueMetricsInitializer(
        queueMetrics: ObjectProvider<SuspendoQueueMetrics>,
        registry: MeterRegistry,
    ): SmartInitializingSingleton = SmartInitializingSingleton { queueMetrics.ifAvailable?.bindTo(registry) }

    /** Binds [suspendoRetentionMetrics] (when present) after singletons initialize. */
    @Bean
    public fun suspendoRetentionMetricsInitializer(
        retentionMetrics: ObjectProvider<SuspendoRetentionMetrics>,
        registry: MeterRegistry,
    ): SmartInitializingSingleton = SmartInitializingSingleton { retentionMetrics.ifAvailable?.bindTo(registry) }

    /** Binds [suspendoStepDurationMetrics] (when present) after singletons initialize. */
    @Bean
    public fun suspendoStepDurationMetricsInitializer(
        stepDurationMetrics: ObjectProvider<SuspendoStepDurationMetrics>,
        registry: MeterRegistry,
    ): SmartInitializingSingleton = SmartInitializingSingleton { stepDurationMetrics.ifAvailable?.bindTo(registry) }
}
