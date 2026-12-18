package dev.suspendo.ktor

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.Clock
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.SchemaMismatchEvent
import dev.suspendo.core.SchemaMismatchPolicy
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.StepCompletedEvent
import dev.suspendo.core.TimerPoller
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.WorkflowId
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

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
 * Attribute key under which the plugin exposes its workflow-invocation knobs
 * (design notes D10 v2) — the `workflow { ... }` [WorkflowConfig] hosts read
 * at their own `Suspendo.workflow(...)` call sites:
 * `application.attributes[SuspendoWorkflowKey]`. Present from plugin install
 * on — the engine defaults hold when the block was not configured (workflow
 * knobs have no "disabled" state, unlike the opt-in blocks).
 */
public val SuspendoWorkflowKey: AttributeKey<WorkflowConfig> = AttributeKey("SuspendoWorkflow")

/**
 * Attribute key under which the plugin exposes the [kotlinx.coroutines.Job] of
 * its timer poller (the scan loop started by [TimerPoller.start]), when the
 * `timers { ... }` block is enabled: `application.attributes[SuspendoTimerPollerJobKey]`.
 * Absent when the block is not enabled; present (and active) from
 * `ApplicationStarted`, cancelled by shutdown.
 */
public val SuspendoTimerPollerJobKey: AttributeKey<Job> = AttributeKey("SuspendoTimerPollerJob")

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
 * Configuration of the durable-timer poller (design notes D4), enabled via
 * `timers { ... }` on [SuspendoConfig]. Disabled by default — an application
 * without durable sleeps pays for no timer scans.
 */
public class TimersConfig {

    /**
     * How often the poller scans the journal for due timers. A timer fires
     * within `[dueAt, dueAt + scanInterval]` — the interval is the worst-case
     * lateness, so size it to the latency budget (the cost is one
     * `pollDueTimers` query per scan per host). Defaults to 5 seconds.
     */
    public var scanInterval: Duration = 5.seconds

    /**
     * Re-invokes the workflow a due timer belongs to — the host owns the
     * workflow bodies, so resumption is a callback (the resumed run replays
     * from the top, completed steps are skipped, and the sleep continues past
     * its deadline). Required. Invoked on the plugin's timer scope; the plugin
     * launches each resumption as its own coroutine, so a failing run is
     * logged and isolated — it never kills the scan loop.
     */
    public var resume: (suspend (TimerRecord) -> Unit)? = null
}

/**
 * Configuration of the workflow-invocation knobs (design notes D10 v2),
 * enabled via `workflow { ... }` on [SuspendoConfig]. The plugin runs no
 * workflow invocations of its own — the host owns the workflow bodies, the
 * same split as the timer poller's `resume` callback — so the configured
 * values are exposed back through [SuspendoWorkflowKey] for the host to
 * thread into its own call sites:
 *
 * ```
 * val workflow = application.attributes[SuspendoWorkflowKey]
 * Suspendo.workflow(
 *     id, journal,
 *     schemaMismatchPolicy = workflow.schemaMismatchPolicy,
 *     onSchemaMismatch = workflow.onSchemaMismatch,
 *     onStepCompleted = workflow.onStepCompleted,
 * ) { ... }
 * ```
 */
public class WorkflowConfig {

    /**
     * The replay-time schema-mismatch policy (design notes D10 v2) the host
     * passes to [dev.suspendo.core.Suspendo.workflow]'s `schemaMismatchPolicy`
     * knob — [dev.suspendo.core.SchemaMismatchPolicy.WARN_AND_CONTINUE] by
     * default, the engine's own default, so reading the attribute without
     * configuring the block reproduces the engine behaviour.
     */
    public var schemaMismatchPolicy: SchemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE

    /**
     * The mismatch hook the host passes to
     * [dev.suspendo.core.Suspendo.workflow]'s `onSchemaMismatch` — for
     * example the `suspendo.step.schema.mismatch` counter increment
     * (suspendo-micrometer's `SuspendoSchemaMismatchMetrics`). Defaults to a
     * no-op; the hook fires once per detected mismatch under every policy.
     */
    public var onSchemaMismatch: (SchemaMismatchEvent) -> Unit = {}

    /**
     * The completion hook the host passes to
     * [dev.suspendo.core.Suspendo.workflow]'s `onStepCompleted` — for example
     * the `suspendo.step.duration` histogram record (suspendo-micrometer's
     * `SuspendoStepDurationMetrics`). Defaults to a no-op; the hook fires once
     * per first-run step completion and never on replay or failure (issue
     * #288).
     */
    public var onStepCompleted: (StepCompletedEvent) -> Unit = {}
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
// TooManyFunctions: the block DSL is the plugin's configuration surface —
// every opt-in block (admin/timers/workflow/metrics/...) owns one pair on
// this class; splitting them off would fragment the documented
// `install(Suspendo) { ... }` shape (issue #269).
@Suppress("TooManyFunctions")
public class SuspendoConfig {

    /**
     * The journal the workflows' steps, pollers, and admin routes read and
     * append to — the placeholder workers poll nothing today. Required —
     * installing the plugin without one fails fast.
     */
    public var journal: Journal? = null

    /**
     * Number of placeholder worker coroutines the plugin starts. The hosts
     * start no adoption loop today: these coroutines poll a stub that always
     * reports "no work", so nothing is pulled from the journal and no
     * orphaned run is adopted by installing the plugin — a host that wants
     * crash recovery runs `PostgresWorker` (`suspendo-postgres`) itself, as
     * the examples do. `workers` currently sizes only these placeholder
     * coroutines and the shutdown drain. Defaults to the CPU count.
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
     * from the journal's `RunListing` capability, plus — on a journal that
     * also implements `RunQuery` (D24) — `GET
     * {basePath}/runs/{workflowId}/snapshot`. Repeat calls reconfigure
     * the same [AdminConfig]. Enabling with a journal that lacks the
     * capability fails fast at startup (see [Suspendo]).
     */
    public fun admin(block: AdminConfig.() -> Unit) {
        admin = (admin ?: AdminConfig()).apply(block)
    }

    /**
     * Durable-timer poller configuration (design notes D4); `null` — the
     * default — keeps it disabled (no timer scans). Enabling with a journal
     * that does not implement the timer operations fails fast at startup
     * (see [Suspendo]).
     */
    public var timers: TimersConfig? = null

    /**
     * Enables and configures the durable-timer poller (design notes D4): a
     * scan loop over [TimersConfig.scanInterval] that delivers every due
     * timer to [TimersConfig.resume], started with the application and
     * cancelled before the workers drain. Repeat calls reconfigure the same
     * [TimersConfig]. Enabling with a journal that lacks the timer
     * capability fails fast at startup (see [Suspendo]).
     */
    public fun timers(block: TimersConfig.() -> Unit) {
        timers = (timers ?: TimersConfig()).apply(block)
    }

    /** Workflow-invocation knob configuration (design notes D10 v2); see [WorkflowConfig]. */
    public var workflow: WorkflowConfig? = null

    /**
     * Configures the workflow-invocation knobs (design notes D10 v2): the
     * replay schema-mismatch policy and its counter hook. The plugin hosts no
     * workflow call sites of its own (the host owns the bodies), so the
     * configured values are exposed back through [SuspendoWorkflowKey] — the
     * engine defaults hold for knobs the block leaves untouched. Repeat calls
     * reconfigure the same [WorkflowConfig].
     */
    public fun workflow(block: WorkflowConfig.() -> Unit) {
        workflow = (workflow ?: WorkflowConfig()).apply(block)
    }

    /**
     * Opt-in Micrometer metrics configuration (issue #66); `null` — the
     * default — keeps metrics disabled (no `suspendo-micrometer` dependency
     * required).
     */
    public var metrics: MetricsConfig? = null

    /**
     * Enables Micrometer journal status gauges (`suspendo.journal.steps`,
     * tagged by `status`) and — when the `queues { ... }` block declares queue
     * specs — the per-queue gauges (`suspendo.queue.depth` /
     * `suspendo.queue.dead`, tagged by `queue`, issue #123; the tag domain is
     * the registered specs). Requires `io.github.suspendo-dev:suspendo-micrometer`
     * on the classpath and a journal implementing `StepStatusCounts` (plus
     * `QueueJournal` when queue specs are declared); repeat
     * calls reconfigure the same [MetricsConfig].
     */
    public fun metrics(block: MetricsConfig.() -> Unit) {
        metrics = (metrics ?: MetricsConfig()).apply(block)
    }

    /** Opt-in scheduled workflows configuration (D16); `null` keeps schedule polling disabled. */
    public var schedules: SchedulesConfig? = null

    /**
     * Enables code-declared schedules reconciled via `Suspendo.applySchedules` at startup and
     * driven by a hosted `SchedulePoller` stopped before worker drain. Repeat calls reconfigure
     * the same [SchedulesConfig].
     */
    public fun schedules(block: SchedulesConfig.() -> Unit) {
        schedules = (schedules ?: SchedulesConfig()).apply(block)
    }

    /** Opt-in signal wakeup poller configuration (D17); `null` keeps signal polling disabled. */
    public var signals: SignalsConfig? = null

    /**
     * Enables the hosted `SignalPoller` scan loop (started with the application, cancelled
     * before worker drain). Repeat calls reconfigure the same [SignalsConfig].
     */
    public fun signals(block: SignalsConfig.() -> Unit) {
        signals = (signals ?: SignalsConfig()).apply(block)
    }

    /** Opt-in durable queues poller configuration (D18); `null` keeps queue polling disabled. */
    public var queues: QueuesConfig? = null

    /**
     * Enables the hosted `QueuePoller` scan loop (started with the application, cancelled
     * before worker drain). Repeat calls reconfigure the same [QueuesConfig].
     */
    public fun queues(block: QueuesConfig.() -> Unit) {
        queues = (queues ?: QueuesConfig()).apply(block)
    }

    /** Opt-in journal retention configuration (D20, issue #120); `null` keeps scheduled pruning disabled. */
    public var retention: RetentionConfig? = null

    /**
     * Enables the drain-aware scheduled prune loop (design notes D20, issue
     * #120): a scan loop over [RetentionConfig.pruneInterval] that deletes
     * terminal-run history older than [RetentionConfig.retention] in bounded
     * [RetentionConfig.batchSize] batches, started with the application and
     * cancelled before worker drain. Repeat calls reconfigure the same
     * [RetentionConfig]. Enabling without a positive retention, or with a
     * journal that lacks `RetentionOps`, fails fast at startup (see
     * [RetentionConfig] for the #140 caveat this opt-in accepts).
     */
    public fun retention(block: RetentionConfig.() -> Unit) {
        retention = (retention ?: RetentionConfig()).apply(block)
    }
}

/**
 * Suspendo Ktor plugin (issue #7, design notes D6): starts worker coroutines
 * at application startup and stops them with drain-aware shutdown semantics —
 * stop, wait (bounded), release. The plugin starts no adoption loop today:
 * these coroutines are placeholders that poll a stub always reporting "no
 * work", so nothing is pulled from the journal and no orphaned run is adopted
 * by installing the plugin — a host that wants crash recovery runs
 * `PostgresWorker` (`suspendo-postgres`) itself, as the examples do;
 * `workers` sizes these placeholder coroutines and the drain.
 *
 * Lifecycle wiring:
 * - `ApplicationStarted` — raised after all modules (and this plugin) have
 *   installed and before the engine starts accepting traffic; workers
 *   [start][WorkerHost.start] here, and so does the timer poller when the
 *   `timers { ... }` block is enabled. (`ApplicationStarting` fires *before*
 *   module loading in Ktor, so a plugin installed the usual way — inside a
 *   module — would never see it.)
 * - `ApplicationStopping` — first the timer poller's scan loop is cancelled
 *   (when enabled), so no new runs are resumed during the drain; then workers
 *   [drain][WorkerHost.drain] for [SuspendoConfig.drainTimeout] and are
 *   released ([close][WorkerHost.close]) — the documented safe order
 *   (docs site: *Timer poller wiring*).
 * - `ApplicationStopped` — `close` again as a backstop, so no worker
 *   coroutine can outlive the application; the timer scope is cancelled here
 *   too, after the drain.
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
 * read-only run routes under [AdminConfig.basePath] — see
 * [suspendoAdminRoutes].
 *
 * Durable timers (design notes D4) are opt-in via `timers { scanInterval = ...;
 * resume = { ... } }` — disabled by default (no scans). When enabled, the
 * plugin runs the [TimerPoller] scan loop on a dedicated supervised scope:
 * started at `ApplicationStarted`, its job cancelled at `ApplicationStopping`
 * *before* the worker drain, the scope cancelled at `ApplicationStopped`. Each
 * due timer is delivered to [TimersConfig.resume] as its own coroutine on that
 * scope, so a failing run is logged and isolated — it never kills the loop.
 * Enabling with a journal that does not implement the timer operations fails
 * fast at install time (see [requireTimerCapability]) — mirroring the admin
 * capability check above.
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
    }

    // Workflow knobs (design notes D10 v2) — always exposed: the engine
    // defaults hold when the host did not configure the block, so
    // SuspendoWorkflowKey is readable from plugin install on (unlike the
    // opt-in blocks above, workflow knobs have no "disabled" state).
    application.attributes.put(SuspendoWorkflowKey, config.workflow ?: WorkflowConfig())

    // Pollers (D4/D16/D17/D18) — wired BEFORE the worker subscriptions below so
    // their ApplicationStopping handlers cancel the scan loops first and the
    // drain handler runs second: the documented safe shutdown order.
    config.timers?.let { installTimerPoller(application, journal, it) }
    val onScheduleTriggered = config.schedules?.let { installSchedulePoller(application, journal, it) }
    config.signals?.let { installSignalPoller(application, journal, it) }
    config.queues?.let { installQueuePoller(application, journal, it) }
    config.retention?.let { installRetentionPruner(application, journal, it) }

    if (admin != null) {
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
                listing = journal as RunListing,
                writeOps = journal as? AdminWriteOps,
                query = journal as? RunQuery,
            )
            suspendoScheduleAdminRoutes(
                basePath = admin.basePath,
                schedules = journal as? ScheduleJournal,
                onTriggered = onScheduleTriggered,
            )
            suspendoScheduleBackfillAdminRoutes(
                basePath = admin.basePath,
                schedules = journal as? ScheduleJournal,
            )
            suspendoSideEffectAdminRoutes(
                basePath = admin.basePath,
                resolutionOps = journal as? SideEffectResolutionOps,
            )
            suspendoQueueAdminRoutes(
                basePath = admin.basePath,
                queueJournal = journal as? QueueJournal,
                specs = config.queues?.specs.orEmpty().toList(),
            )
            suspendoRetentionAdminRoutes(
                basePath = admin.basePath,
                retentionOps = journal as? RetentionOps,
            )
        }
    }

    config.metrics?.let { installMetrics(journal, it, config.queues?.specs.orEmpty()) }

    val host: WorkerHost = PollingWorkerHost(
        workerCount = config.workers,
        // No adoption loop: the claim protocol itself has landed (design notes
        // D5, `PostgresWorker`) but the hosts wire none of it — implementing
        // the loop here or removing `workers` is the open decision tracked in
        // issue #181.
        poll = { false },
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

/**
 * Wires the plugin-owned [TimerPoller] (design notes D4) for a non-null
 * `timers { ... }` configuration — called from the [Suspendo] plugin body
 * before the worker subscriptions, so the shutdown handlers subscribe in the
 * documented order: poller cancelled first, workers drain second.
 *
 * Fails fast at install time on a non-positive [TimersConfig.scanInterval], a
 * missing [TimersConfig.resume] callback (the host owns the workflow bodies,
 * so resumption is a callback), and a journal that does not implement the
 * timer operations — mirroring the admin capability checks.
 */
private fun installTimerPoller(application: Application, journal: Journal, timers: TimersConfig) {
    require(timers.scanInterval.isPositive()) {
        "Suspendo timers `scanInterval` must be positive, got ${timers.scanInterval}"
    }
    val resume = checkNotNull(timers.resume) {
        "Suspendo timers require a `resume` callback — the host owns the workflow bodies, so resumption " +
            "is a callback: set `resume = { timer -> ... }` inside timers { ... } or remove the timers block"
    }
    requireTimerCapability(journal)

    // One supervised scope for the scan loop and every run it resumes, deliberately
    // independent of the application's coroutine context (same policy as the workers).
    // A failing resumption fails only its own coroutine and is logged here; the scan
    // loop keeps running. The scope is cancelled at ApplicationStopped, after the drain.
    val scope = CoroutineScope(
        SupervisorJob() +
            CoroutineName("suspendo-timer-poller") +
            CoroutineExceptionHandler { _, throwable ->
                if (throwable !is CancellationException) {
                    application.log.error("Suspendo timer resumption failed", throwable)
                }
            },
    )
    val poller = TimerPoller(
        journal = journal,
        clock = Clock.system,
        scanInterval = timers.scanInterval.toJavaDuration(),
        // Launch, never run inline (timer-poller-wiring docs): a failing run
        // fails its own coroutine on the scope, not the scan loop.
        resume = { timer -> scope.launch { resume(timer) } },
    )

    application.monitor.subscribe(ApplicationStarted) {
        application.attributes.put(SuspendoTimerPollerJobKey, poller.start(scope))
    }
    application.monitor.subscribe(ApplicationStopping) {
        // Cancels the job, not the scope: runs the poller already resumed keep
        // going through the drain; the scope itself is cancelled at
        // ApplicationStopped, after the drain (the third step of the documented
        // shutdown order).
        application.attributes.getOrNull(SuspendoTimerPollerJobKey)?.cancel()
    }
    application.monitor.subscribe(ApplicationStopped) {
        scope.cancel() // backstop: no scan or resumed run outlives the application
    }
}

/**
 * Fail-fast capability check for the `timers { ... }` block: a journal that
 * does not implement the timer operations must be rejected at startup, not on
 * the first scan.
 *
 * [Journal] *extends* `dev.suspendo.core.TimerJournal`, so every journal
 * implements the interface statically — the capability is behavioral: a backend
 * that has not implemented the timer operations inherits [TimerJournal]'s
 * throwing defaults. A read-only probe of [TimerJournal.lookupTimer] with a
 * synthetic ref distinguishes the two: a capable backend returns (null for an
 * unknown ref), an incapable one throws `UnsupportedOperationException`.
 */
private fun requireTimerCapability(journal: Journal) {
    val probeRef = TimerRef(WorkflowId("suspendo-timer-capability-probe"), "probe")
    try {
        runBlocking { journal.lookupTimer(probeRef) }
    } catch (e: UnsupportedOperationException) {
        throw IllegalStateException(
            "Suspendo timers require a journal implementing the timer protocol (dev.suspendo.core.TimerJournal) " +
                "— ${journal::class.qualifiedName} does not — use a capable backend or remove the timers block",
            e,
        )
    }
}
