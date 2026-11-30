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
}
