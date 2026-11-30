package dev.suspendo.ktor

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.application.log
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.util.AttributeKey
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Attribute key under which the installed plugin exposes its [WorkerHost],
 * so embedders and diagnostics can observe the worker lifecycle:
 * `application.attributes[SuspendoWorkerHostKey]`.
 */
public val SuspendoWorkerHostKey: AttributeKey<WorkerHost> = AttributeKey("SuspendoWorkerHost")

/**
 * Attribute key under which the plugin records the [DrainResult] of the
 * shutdown drain, so tests and diagnostics can verify how an application
 * stopped: `application.attributes[SuspendoDrainResultKey]`.
 */
public val SuspendoDrainResultKey: AttributeKey<DrainResult> = AttributeKey("SuspendoDrainResult")

/**
 * Configuration of the read-only admin routes (issue #28), enabled via
 * `admin { ... }` on [SuspendoConfig]. Disabled by default — security-first,
 * like cohort's endpoints: an operator opts in explicitly.
 */
public class AdminConfig {

    /**
     * Path prefix the admin routes mount under. Defaults to `/admin`.
     */
    public var basePath: String = "/admin"
}

/**
 * Configuration of the [Suspendo] plugin:
 *
 * ```
 * install(Suspendo) {
 *     journal = PostgresJournal(dataSource)
 *     workers = 4
 *     drainTimeout = 30.seconds
 * }
 * ```
 */
public class SuspendoConfig {

    /**
     * The journal every worker polls and appends to. Required — installing
     * the plugin without one fails fast.
     */
    public var journal: Journal? = null

    /**
     * Number of worker coroutines pulling work. Defaults to the CPU count.
     */
    public var workers: Int = Runtime.getRuntime().availableProcessors()

    /**
     * Upper bound for the shutdown drain (see [Suspendo] for how it interacts
     * with `server.stop(gracePeriod, timeout)`). Defaults to 30 seconds.
     */
    public var drainTimeout: Duration = 30.seconds

    /**
     * Admin routes configuration (issue #28); `null` — the default — keeps
     * them disabled (no routes registered).
     */
    public var admin: AdminConfig? = null

    /**
     * Enables and configures the read-only admin routes (issue #28):
     * `GET {basePath}/runs` and `GET {basePath}/runs/{workflowId}` served
     * from the journal's `RunListing` capability. Repeat calls reconfigure
     * the same [AdminConfig]. Enabling with a journal that lacks the
     * capability fails fast at startup (see [Suspendo]).
     */
    public fun admin(block: AdminConfig.() -> Unit) {
        admin = (admin ?: AdminConfig()).apply(block)
    }
}

/**
 * Suspendo Ktor plugin (issue #7, design notes D6): starts worker coroutines
 * at application startup and stops them with drain-aware shutdown semantics —
 * stop pulling new work, wait for in-flight work (bounded), release.
 *
 * Lifecycle wiring:
 * - `ApplicationStarted` — raised after all modules (and this plugin) have
 *   installed and before the engine starts accepting traffic; workers
 *   [start][WorkerHost.start] here. (`ApplicationStarting` fires *before*
 *   module loading in Ktor, so a plugin installed the usual way — inside a
 *   module — would never see it.)
 * - `ApplicationStopping` — workers [drain][WorkerHost.drain] for
 *   [SuspendoConfig.drainTimeout], then are released ([close][WorkerHost.close]);
 * - `ApplicationStopped` — `close` again as a backstop, so no worker
 *   coroutine can outlive the application.
 *
 * Interplay with `server.stop(gracePeriod, timeout)`: Ktor's `gracePeriod` and
 * `timeout` govern in-flight *requests* only — the engine stops the connectors
 * and drains active calls first. *After* that, Ktor raises
 * `ApplicationStopping`, and the Suspendo drain runs synchronously inside
 * that handler, blocking the completion of `stop(...)` for up to
 * `drainTimeout` (event handlers are plain functions, so the drain uses
 * `runBlocking`). The wall-clock shutdown of an embedded server is therefore
 * roughly `gracePeriod (+ timeout) + drain`, where `drain` is bounded by
 * `drainTimeout` — a bound this plugin enforces, not one `stop(...)` enforces.
 * Size `drainTimeout` to fit your termination budget (e.g. Kubernetes
 * `terminationGracePeriodSeconds`); an overrun leaves the process alive past
 * `stop(...)`'s own limits, cancelling in-flight steps mid-way (safe by the
 * journal protocol, but wasteful).
 *
 * Workers run in a dedicated supervised scope, deliberately independent of the
 * application's coroutine context — Ktor cancelling its own context at stop
 * does not cancel them; the handlers above are the only thing that does.
 *
 * Admin routes (issue #28) are opt-in via `admin { basePath = ... }` —
 * disabled by default. When enabled, the plugin fails fast here (install
 * time) unless the configured journal implements `dev.suspendo.core.RunListing`,
 * installs kotlinx-serialization JSON content negotiation, and mounts the
 * read-only listing routes under [AdminConfig.basePath] — see
 * [suspendoAdminRoutes].
 */
public val Suspendo: ApplicationPlugin<SuspendoConfig> = createApplicationPlugin(
    name = "Suspendo",
    createConfiguration = ::SuspendoConfig,
) {
    val config = pluginConfig

    require(config.workers > 0) { "Suspendo `workers` must be positive, got ${config.workers}" }
    check(config.drainTimeout.isPositive()) { "Suspendo `drainTimeout` must be positive, got $config.drainTimeout" }
    val journal: Journal = checkNotNull(config.journal) {
        "Suspendo requires a journal — set `journal = ...` inside install(Suspendo) { ... }"
    }

    val admin = config.admin
    if (admin != null) {
        require(admin.basePath.isNotBlank()) {
            "Suspendo admin `basePath` must not be blank, got ${admin.basePath}"
        }
        check(journal is RunListing) {
            "Suspendo admin routes require a journal implementing dev.suspendo.core.RunListing " +
                "(${journal::class.qualifiedName} does not) — use a capable backend or disable admin"
        }
        // The admin routes serve JSON via Ktor's standard content negotiation
        // (issue #28). Installing here keeps `install(Suspendo)` self-contained;
        // if the application configures its own ContentNegotiation *after*
        // installing Suspendo, that configuration wins and serves these routes.
        application.install(ContentNegotiation) {
            json()
        }
        application.routing {
            suspendoAdminRoutes(
                basePath = admin.basePath,
                listing = journal,
                writeOps = journal as? AdminWriteOps,
            )
        }
    }

    val host: WorkerHost = PollingWorkerHost(
        workerCount = config.workers,
        poll = { false }, // temporary stub: the claim protocol lands with the engine (#1)
    )

    application.attributes.put(SuspendoWorkerHostKey, host)

    application.monitor.subscribe(ApplicationStarted) {
        host.start()
    }

    application.monitor.subscribe(ApplicationStopping) {
        // Ktor raises ApplicationStopping on the stopping thread with plain
        // (non-suspend) handlers — block that thread for the bounded drain,
        // so stop(...) does not complete while workers are still running.
        val result = runBlocking { host.drain(config.drainTimeout) }
        application.attributes.put(SuspendoDrainResultKey, result)
        if (result == DrainResult.TimedOut) {
            application.log.warn(
                "Suspendo drain timed out after ${config.drainTimeout} — in-flight workers were cancelled"
            )
        }
        host.close()
    }

    application.monitor.subscribe(ApplicationStopped) {
        host.close()
    }
}
