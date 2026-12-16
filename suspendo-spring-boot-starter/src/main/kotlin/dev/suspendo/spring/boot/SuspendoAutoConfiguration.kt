package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.SignalPoller
import dev.suspendo.spring.SuspendoHealth
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoPollers
import dev.suspendo.spring.SuspendoPruneListener
import dev.suspendo.spring.SuspendoQueueSpecs
import dev.suspendo.spring.SuspendoRetentionPruner
import dev.suspendo.spring.SuspendoScheduleHandlers
import dev.suspendo.spring.SuspendoSettings
import dev.suspendo.spring.SuspendoSignalResumer
import kotlin.coroutines.cancellation.CancellationException
import org.apache.commons.logging.LogFactory
import org.springframework.beans.factory.ObjectProvider
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean
import java.time.Duration

/**
 * Spring Boot autoconfiguration for Suspendo (slice 2 of the Spring
 * integration): installs the slice-1 [SuspendoLifecycle] into a Boot
 * application so the user adds the starter dependency and a `Journal` bean —
 * nothing else. Registered via
 * `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`.
 *
 * **Condition — [ConditionalOnBean] on [Journal].** Suspendo autoconfigures
 * only when the user defined a `Journal` bean; absence is a deliberate
 * "this application does not use suspendo" signal, so the condition backs off
 * silently instead of failing fast (autoconfigurations must never break an
 * application that simply does not use them). Boot evaluates
 * `@ConditionalOnBean` on autoconfiguration classes after user configuration
 * classes are registered, so a `Journal` from any application `@Configuration`
 * or `@Bean` method is seen.
 *
 * Back-off: [suspendoSettings], [suspendoLifecycle], [suspendoHealth] and
 * [suspendoHealthIndicator] are [ConditionalOnMissingBean], so beans the user
 * defined explicitly (e.g. the plain-Spring
 * [dev.suspendo.spring.SuspendoSpringConfig] wiring of slice 1) win over the
 * autoconfigured ones. The health beans (issue #50): [suspendoHealth] is the
 * plain check state, [suspendoHealthIndicator] its actuator adapter — the
 * indicator additionally requires Spring Boot Actuator on the classpath
 * (`@ConditionalOnClass`, actuator is `compileOnly` here): without actuator
 * there is no health endpoint to serve, and the starter must not force the
 * jar on consumers.
 */
@AutoConfiguration
@ConditionalOnBean(Journal::class)
@EnableConfigurationProperties(SuspendoProperties::class)
@Suppress("TooManyFunctions") // cohesive Spring Boot @Bean declarations for lifecycle, pollers, and health
public class SuspendoAutoConfiguration {

    /**
     * The settings bean, bound from [SuspendoProperties] — this removes the
     * slice-1 need for an explicit `SuspendoSettings` bean.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoSettings(properties: SuspendoProperties): SuspendoSettings =
        SuspendoSettings(
            workers = properties.workers,
            drainTimeoutMillis = properties.drainTimeoutMillis,
            schemaMismatchPolicy = properties.schemaMismatchPolicy,
        )

    /**
     * Autoconfigures [SchedulePoller] when the application registers a
     * [SuspendoScheduleHandlers] bean (D16). Schedules stay code-declared via
     * `Suspendo.applySchedules`; fails fast if [journal] lacks `ScheduleJournal`.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(SuspendoScheduleHandlers::class)
    public fun suspendoSchedulePoller(
        journal: Journal,
        handlers: SuspendoScheduleHandlers,
        properties: SuspendoProperties,
    ): SchedulePoller = SchedulePoller(
        journal = journal,
        // PIT (issue #203): the compiler-generated null-check intrinsics after these
        // property reads survive mutation testing as equivalent mutants — the values
        // cannot be null. Same for the signal/queue poller and retention pruner beans.
        scanInterval = Duration.ofMillis(properties.schedules.scanIntervalMillis),
        handlers = handlers.handlers,
    )

    /**
     * Autoconfigures [SignalPoller] when the application registers a
     * [SuspendoSignalResumer] bean (D17); isolates per-wait resumption errors so
     * the scan loop keeps running. Fails fast if [journal] lacks `SignalJournal`.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(SuspendoSignalResumer::class)
    public fun suspendoSignalPoller(
        journal: Journal,
        resumer: SuspendoSignalResumer,
        properties: SuspendoProperties,
    ): SignalPoller = SignalPoller(
        journal = journal,
        scanInterval = Duration.ofMillis(properties.signals.scanIntervalMillis),
        resume = { wait ->
            // PIT (issue #203): the surviving mutants of this lambda are the coroutine
            // state-machine intrinsics (the throwOnFailure prologue, the Unit-as-null
            // return, the COROUTINE_SUSPENDED marker check) — equivalent in practice.
            // The behavioural failure paths below (log-and-continue, cancellation
            // rethrow) are pinned by SuspendoSignalPollerSpec.
            runCatching { resumer.resume(wait) }.onFailure { cause ->
                if (cause is CancellationException) throw cause
                log.error("Suspendo signal resumption failed for ${wait.ref}", cause)
            }
        },
    )

    /**
     * Autoconfigures [QueuePoller] when the application registers a
     * [SuspendoQueueSpecs] bean (D18). Fails fast if [journal] lacks `QueueJournal`.
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnBean(SuspendoQueueSpecs::class)
    public fun suspendoQueuePoller(
        journal: Journal,
        queues: SuspendoQueueSpecs,
        properties: SuspendoProperties,
    ): QueuePoller = QueuePoller(
        journal = journal,
        queues = queues.specs,
        leaseDuration = Duration.ofMillis(properties.queues.leaseDurationMillis),
        scanInterval = Duration.ofMillis(properties.queues.scanIntervalMillis),
    )

    /**
     * Autoconfigures the scheduled retention prune loop (issue #120, design
     * notes D20) when `suspendo.retention.enabled=true`: hosted in
     * [SuspendoPollers] exactly like the other pollers — started with the
     * context by [suspendoLifecycle], cancelled before the worker drain.
     * Fails fast at startup when enabled with an absent or non-positive
     * `suspendo.retention.retention-millis` / `batch-size` /
     * `prune-interval-millis` (there is no default retention by design, D20)
     * or a journal without `RetentionOps`. Property absent or `enabled=false`
     * → nothing scheduled. Micrometer counting wires in through
     * [SuspendoPruneListener] beans (see [SuspendoMetricsAutoConfiguration]).
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnProperty(prefix = "suspendo.retention", name = ["enabled"], havingValue = "true", matchIfMissing = false)
    public fun suspendoRetentionPruner(
        journal: Journal,
        properties: SuspendoProperties,
        pruneListeners: ObjectProvider<SuspendoPruneListener>,
    ): SuspendoRetentionPruner = SuspendoRetentionPruner(
        journal = journal,
        retention = Duration.ofMillis(
            checkNotNull(properties.retention.retentionMillis) {
                "Suspendo retention requires `suspendo.retention.retention-millis` — set it to a positive number of " +
                    "milliseconds or set suspendo.retention.enabled=false (there is no default retention by design, " +
                    "D20: keep-everything holds until asked)"
            },
        ),
        batchSize = properties.retention.batchSize,
        pruneInterval = Duration.ofMillis(properties.retention.pruneIntervalMillis),
        listeners = pruneListeners.stream().toList(),
    )

    /** Collects optional [SchedulePoller], [SignalPoller], [QueuePoller], and [SuspendoRetentionPruner] beans for [suspendoLifecycle]. */
    @Bean
    @ConditionalOnMissingBean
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
     * The lifecycle bean driving the worker host and any configured pollers
     * (same bean name and shape as
     * [dev.suspendo.spring.SuspendoSpringConfig.suspendoLifecycle]).
     */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoLifecycle(
        journal: Journal,
        settings: SuspendoSettings,
        pollers: SuspendoPollers,
    ): SuspendoLifecycle = SuspendoLifecycle(
        journal = journal,
        settings = settings,
        // No adoption loop: the claim protocol itself has landed (design
        // notes D5, PostgresWorker) but the hosts wire none of it — a host
        // that wants crash recovery runs PostgresWorker itself. Slotting a
        // real claim loop in means replacing this lambda only — identical to
        // the stub in SuspendoSpringConfig and the ktor plugin; implementing
        // or removing `workers` is the open decision tracked in issue #181.
        // PIT (issue #203): this stub's surviving state-machine mutants (the
        // throwOnFailure prologue, the null-vs-marker return) are equivalent in
        // context — the host discards the marker and nothing starts the stub in
        // a failed state through the autoconfiguration.
        poll = { false },
        pollers = pollers,
    )

    /**
     * The plain health-state bean (issue #50): running flag + one journal
     * liveness read, adaptable without Boot. Reads the running state from the
     * (autoconfigured or user-defined) lifecycle.
     */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoHealth(journal: Journal, lifecycle: SuspendoLifecycle): SuspendoHealth =
        SuspendoHealth(journal) { lifecycle.isRunning }

    /**
     * The actuator adapter over [suspendoHealth], served by Boot's health
     * endpoint. Backs off without actuator (see class KDoc).
     */
    @Bean
    @ConditionalOnMissingBean
    @ConditionalOnClass(name = ["org.springframework.boot.actuate.health.HealthIndicator"])
    public fun suspendoHealthIndicator(suspendoHealth: SuspendoHealth): SuspendoHealthIndicator =
        SuspendoHealthIndicator(suspendoHealth)

    private companion object {
        private val log = LogFactory.getLog(SuspendoAutoConfiguration::class.java)
    }
}
