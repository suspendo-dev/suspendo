package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.SignalPoller
import org.springframework.beans.factory.ObjectProvider
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration

/**
 * Spring configuration that installs the [SuspendoLifecycle]:
 *
 * ```
 * @Configuration(proxyBeanMethods = false)
 * class AppConfig {
 *     @Bean fun journal() = PostgresJournal(dataSource)
 *     @Bean fun suspendoSettings() = SuspendoSettings(workers = 4, drainTimeoutSeconds = 30)
 * }
 *
 * val context = AnnotationConfigApplicationContext(AppConfig::class.java, SuspendoSpringConfig::class.java)
 * ```
 *
 * The context owns the lifecycle: refresh starts the workers, close drains
 * them (bounded by [SuspendoSettings.drainTimeoutMillis]) and releases what
 * remains. The application must provide exactly one [Journal] and one
 * [SuspendoSettings] bean; both fail fast at refresh otherwise. Spring Boot
 * autoconfiguration (sliced later) removes the need for the explicit
 * [SuspendoSettings] bean.
 */
@Configuration(proxyBeanMethods = false)
public class SuspendoSpringConfig {

    /**
     * Collects optional [SchedulePoller], [SignalPoller], [QueuePoller], and
     * [SuspendoRetentionPruner] beans for [suspendoLifecycle] — a plain-Spring
     * application opts into the scheduled retention prune (issue #120, D20) by
     * declaring a [SuspendoRetentionPruner] bean, exactly like the pollers.
     */
    @Bean
    // LongParameterList: one ObjectProvider per optional hosted task — this is the
    // DI surface that collects what the lifecycle starts (pollers + retention pruner).
    @Suppress("LongParameterList")
    public fun suspendoPollers(
        schedulePoller: ObjectProvider<SchedulePoller>,
        signalPoller: ObjectProvider<SignalPoller>,
        queuePoller: ObjectProvider<QueuePoller>,
        retentionPruner: ObjectProvider<SuspendoRetentionPruner>,
    ): SuspendoPollers = SuspendoPollers(
        schedulePoller = schedulePoller.ifAvailable,
        signalPoller = signalPoller.ifAvailable,
        queuePoller = queuePoller.ifAvailable,
        retentionPruner = retentionPruner.ifAvailable,
    )

    /**
     * The lifecycle bean driving the worker host and any configured pollers.
     * Auto-startup and stop are handled by Spring's default lifecycle processor
     * (see [SuspendoLifecycle.getPhase] for the phase ordering).
     */
    @Bean
    public fun suspendoLifecycle(
        journal: Journal,
        settings: SuspendoSettings,
        pollers: SuspendoPollers,
    ): SuspendoLifecycle = SuspendoLifecycle(
        journal = journal,
        settings = settings,
        // TEMPORARY slice-1 poll stub: the engine claim protocol on
        // Journal has not landed yet. Slotting the real engine in means
        // replacing this lambda only — same as it did for the ktor plugin.
        poll = { false },
        pollers = pollers,
    )
}
