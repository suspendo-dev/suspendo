package dev.suspendo.spring.boot

import org.springframework.boot.context.properties.ConfigurationProperties

/**
 * Boot properties of the [SuspendoAutoConfiguration], bound from the
 * `suspendo.*` namespace (relaxed binding — `suspendo.drain-timeout-millis`
 * in yaml maps onto [drainTimeoutMillis]).
 *
 * Deliberately JavaBean style (mutable `var`s, no constructor binding): a
 * Kotlin constructor-bound class with default values gets a synthetic no-arg
 * constructor from the compiler, which defeats both Boot's runtime binding
 * (`@ConstructorBinding` is copied onto it and rejected) and the kapt-run
 * configuration processor (single-parameterized-constructor deduction fails).
 * Setters bind, defaults hold, and the kapt configuration processor
 * generates `spring-configuration-metadata.json` for IDE autocomplete.
 */
@ConfigurationProperties(prefix = "suspendo")
public class SuspendoProperties {

    /**
     * Number of worker coroutines pulling work; the `suspendo.workers`
     * property, 4 by default (matches [dev.suspendo.spring.SuspendoSettings]).
     */
    public var workers: Int = 4

    /**
     * Upper bound for the shutdown drain, in milliseconds (see
     * [dev.suspendo.spring.SuspendoLifecycle] for the phase interplay with a
     * web server); the `suspendo.drain-timeout-millis` property, 30000 by
     * default.
     */
    public var drainTimeoutMillis: Long = 30000

    /** Micrometer metrics settings (`suspendo.metrics.*`). */
    public val metrics: Metrics = Metrics()

    /** Schedule poller settings (`suspendo.schedules.*`). */
    public val schedules: Poller = Poller()

    /** Signal wakeup poller settings (`suspendo.signals.*`). */
    public val signals: Poller = Poller()

    /** Queue poller settings (`suspendo.queues.*`). */
    public val queues: Queues = Queues()

    /** Nested properties for Micrometer metrics auto-binding (`suspendo.metrics.*`). */
    public class Metrics {

        /**
         * Enables auto-binding of Suspendo's Micrometer journal status gauges
         * (`suspendo.journal.steps`) when `suspendo-micrometer` and a
         * `MeterRegistry` bean are present; `suspendo.metrics.enabled`, `false`
         * by default (explicit opt-in).
         */
        public var enabled: Boolean = false
    }

    /** Shared poller scan-interval settings (`suspendo.schedules.*` / `suspendo.signals.*`). */
    public class Poller {

        /** Scan interval in milliseconds; 5000 by default (matching the Ktor plugin). */
        public var scanIntervalMillis: Long = 5000
    }

    /** Queue poller settings (`suspendo.queues.*`, D18). */
    public class Queues {

        /** Scan interval in milliseconds; 200 by default (matching `QueuePoller`). */
        public var scanIntervalMillis: Long = 200

        /** Lease duration per claimed item in milliseconds; 30000 by default (matching `QueuePoller`). */
        public var leaseDurationMillis: Long = 30000
    }
}
