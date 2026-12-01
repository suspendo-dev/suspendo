package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.micrometer.SuspendoJournalMetrics
import io.micrometer.core.instrument.MeterRegistry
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
 * `suspendo.metrics.enabled=true` is set (disabled by default).
 */
@AutoConfiguration(
    after = [SuspendoAutoConfiguration::class],
    afterName = [
        "org.springframework.boot.actuate.autoconfigure.metrics.MetricsAutoConfiguration",
        "org.springframework.boot.actuate.autoconfigure.metrics.CompositeMeterRegistryAutoConfiguration",
    ],
)
@ConditionalOnClass(name = ["dev.suspendo.micrometer.SuspendoJournalMetrics", "io.micrometer.core.instrument.MeterRegistry"])
@ConditionalOnBean(type = ["dev.suspendo.core.Journal", "io.micrometer.core.instrument.MeterRegistry"])
@ConditionalOnProperty(prefix = "suspendo.metrics", name = ["enabled"], havingValue = "true", matchIfMissing = false)
@EnableConfigurationProperties(SuspendoProperties::class)
public class SuspendoMetricsAutoConfiguration {

    /** Exposes `suspendo.journal.steps` gauges as a Micrometer `MeterBinder`; fails fast without `StepStatusCounts`. */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoJournalMetrics(journal: Journal): SuspendoJournalMetrics = SuspendoJournalMetrics(journal)

    /** Binds [suspendoJournalMetrics] after singletons initialize (works with or without Actuator's post-processor). */
    @Bean
    public fun suspendoMetricsInitializer(
        metrics: SuspendoJournalMetrics,
        registry: MeterRegistry,
    ): SmartInitializingSingleton = SmartInitializingSingleton { metrics.bindTo(registry) }
}
