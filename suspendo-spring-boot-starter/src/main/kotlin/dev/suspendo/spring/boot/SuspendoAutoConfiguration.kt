package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoSettings
import org.springframework.boot.autoconfigure.AutoConfiguration
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Bean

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
 * Back-off: [suspendoSettings] and [suspendoLifecycle] are
 * [ConditionalOnMissingBean], so beans the user defined explicitly (e.g. the
 * plain-Spring [dev.suspendo.spring.SuspendoSpringConfig] wiring of slice 1)
 * win over the autoconfigured ones.
 */
@AutoConfiguration
@ConditionalOnBean(Journal::class)
@EnableConfigurationProperties(SuspendoProperties::class)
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
        )

    /**
     * The lifecycle bean driving the worker host (same bean name and shape as
     * [dev.suspendo.spring.SuspendoSpringConfig.suspendoLifecycle]).
     */
    @Bean
    @ConditionalOnMissingBean
    public fun suspendoLifecycle(journal: Journal, settings: SuspendoSettings): SuspendoLifecycle =
        SuspendoLifecycle(
            journal = journal,
            settings = settings,
            // TEMPORARY slice-1 poll stub: the engine claim protocol on
            // Journal has not landed yet. Identical to the stub in
            // SuspendoSpringConfig — it is replaced there once, here once,
            // when the protocol lands.
            poll = { false },
        )
}
