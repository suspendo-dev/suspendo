package dev.suspendo.spring.boot

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.SchemaMismatchPolicy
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
     * Number of placeholder worker coroutines the lifecycle starts — the
     * hosts start no adoption loop today: these coroutines poll a stub that
     * always reports "no work", so no orphaned run is adopted by the
     * starter itself; a host that wants crash recovery runs `PostgresWorker`
     * (`suspendo-postgres`) itself, as the examples do. `workers` currently
     * sizes only these placeholder coroutines and the shutdown drain. The
     * `suspendo.workers` property, 4 by default (matches
     * [dev.suspendo.spring.SuspendoSettings]).
     */
    public var workers: Int = 4

    /**
     * Upper bound for the shutdown drain, in milliseconds (see
     * [dev.suspendo.spring.SuspendoLifecycle] for the phase interplay with a
     * web server); the `suspendo.drain-timeout-millis` property, 30000 by
     * default.
     */
    public var drainTimeoutMillis: Long = 30000

    /**
     * The replay-time schema-mismatch policy (design notes D10 v2) carried on
     * the autoconfigured [dev.suspendo.spring.SuspendoSettings] — a host
     * passes it to `Suspendo.workflow`'s `schemaMismatchPolicy` knob at its
     * own call sites (the hosts run no invocations through this module). The
     * `suspendo.schema-mismatch-policy` property,
     * [SchemaMismatchPolicy.WARN_AND_CONTINUE] by default (relaxed binding —
     * `FAIL_FAST` or `fail_fast` in yaml both bind); an unknown name fails
     * the binding at startup.
     */
    public var schemaMismatchPolicy: SchemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE

    /** Micrometer metrics settings (`suspendo.metrics.*`). */
    public val metrics: Metrics = Metrics()

    /** Schedule poller settings (`suspendo.schedules.*`). */
    public val schedules: Poller = Poller()

    /** Signal wakeup poller settings (`suspendo.signals.*`). */
    public val signals: Poller = Poller()

    /** Queue poller settings (`suspendo.queues.*`). */
    public val queues: Queues = Queues()

    /** Retention prune-loop settings (`suspendo.retention.*`, D20). */
    public val retention: Retention = Retention()

    /** Read-only admin endpoint settings (`suspendo.admin.*`, issue #293). */
    public val admin: Admin = Admin()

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

    /**
     * Retention prune-loop settings (`suspendo.retention.*`, design notes D20,
     * issue #120) for [dev.suspendo.spring.SuspendoRetentionPruner]. Disabled by
     * default — the library never deletes journal history unless the operator
     * asks (D20).
     */
    public class Retention {

        /**
         * Enables the scheduled retention prune loop ([dev.suspendo.spring.SuspendoRetentionPruner],
         * hosted in [dev.suspendo.spring.SuspendoLifecycle] like the pollers — started
         * with the context, cancelled before the worker drain); the
         * `suspendo.retention.enabled` property, `false` by default. With the property
         * absent or `false`, nothing is scheduled.
         */
        public var enabled: Boolean = false

        /**
         * Retention cutoff for terminal-run history in milliseconds — a run is
         * prunable when its header has been terminal for longer than this duration,
         * judged by the backend clock (D20); the `suspendo.retention.retention-millis`
         * property. **Required when [enabled] is true** — there is **no default
         * retention** by design (D20: keep-everything holds until asked); starting
         * with the loop enabled and this absent or non-positive fails fast.
         */
        public var retentionMillis: Long? = null

        /**
         * Upper bound on runs deleted per one prune call; the
         * `suspendo.retention.batch-size` property, [DEFAULT_PRUNE_BATCH_SIZE] (100)
         * by default; must be positive.
         */
        public var batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE

        /**
         * How often the loop scans for prunable runs, in milliseconds; the
         * `suspendo.retention.prune-interval-millis` property, 300000 (five minutes)
         * by default — matching the Ktor `retention { ... }` block's documented
         * default (retention pruning is background garbage collection; the interval
         * only bounds how long a run lingers past its cutoff). Must be positive.
         */
        public var pruneIntervalMillis: Long = 300000
    }

    /**
     * Read-only admin endpoint settings (`suspendo.admin.*`, issue #293) for
     * [SuspendoAdminAutoConfiguration]. Disabled by default — the security-first
     * opt-in mirrors the Ktor `admin { ... }` block: an operator enables the
     * endpoints deliberately and fronts them with their usual auth.
     */
    public class Admin {

        /**
         * Enables the read-only admin endpoints ([SuspendoAdminAutoConfiguration]):
         * the run listing, the run snapshot, the queue views, and the retention
         * count; the `suspendo.admin.enabled` property, `false` by default — with
         * the property absent or `false`, no admin router is registered.
         */
        public var enabled: Boolean = false

        /**
         * Path prefix the admin endpoints mount under; the
         * `suspendo.admin.base-path` property, `/admin` by default (matching the
         * Ktor `admin { ... }` block's default base path).
         */
        public var basePath: String = "/admin"
    }
}
