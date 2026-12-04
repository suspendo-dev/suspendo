package dev.suspendo.ktor

import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.Clock
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.WorkflowContext
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopped
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import dev.suspendo.core.Suspendo as CoreSuspendo

/** Attribute key exposing the [Job] of the plugin-hosted [SchedulePoller] scan loop when `schedules { ... }` is enabled. */
public val SuspendoSchedulePollerJobKey: AttributeKey<Job> = AttributeKey("SuspendoSchedulePollerJob")

/** Attribute key exposing the [Job] of the plugin-hosted [SignalPoller] scan loop when `signals { ... }` is enabled. */
public val SuspendoSignalPollerJobKey: AttributeKey<Job> = AttributeKey("SuspendoSignalPollerJob")

/** Attribute key exposing the [Job] of the plugin-hosted [QueuePoller] scan loop when `queues { ... }` is enabled. */
public val SuspendoQueuePollerJobKey: AttributeKey<Job> = AttributeKey("SuspendoQueuePollerJob")

/** Opt-in scheduled workflows configuration (`schedules { ... }` on [SuspendoConfig], D16); disabled by default. */
public class SchedulesConfig {

    /** How often [SchedulePoller] claims due schedules. Defaults to 5 seconds. */
    public var scanInterval: Duration = 5.seconds

    /** Code-declared schedules reconciled via `Suspendo.applySchedules` on startup. */
    public val specs: MutableList<ScheduleSpec> = mutableListOf()

    /** Workflow handlers keyed by [ScheduleId] invoked on each claimed tick. */
    public val handlers: MutableMap<ScheduleId, suspend WorkflowContext.(Instant) -> Unit> = linkedMapOf()

    /** Declares a [ScheduleSpec] together with its workflow [handler] in one call. */
    public fun schedule(spec: ScheduleSpec, handler: suspend WorkflowContext.(Instant) -> Unit) {
        specs += spec
        handlers[spec.id] = handler
    }
}

/** Opt-in signal wakeup poller configuration (`signals { ... }` on [SuspendoConfig], D17); disabled by default. */
public class SignalsConfig {

    /** How often [SignalPoller] scans for ready signal waits. Defaults to 5 seconds. */
    public var scanInterval: Duration = 5.seconds

    /** Re-invokes the workflow whose signal wait became ready (signal arrived or deadline elapsed). Required. */
    public var resume: (suspend (SignalWaitRecord) -> Unit)? = null
}

/** Opt-in durable queues poller configuration (`queues { ... }` on [SuspendoConfig], D18); disabled by default. */
public class QueuesConfig {

    /** How often [QueuePoller] scans for claimable queue items. Defaults to 200 ms (matching [QueuePoller]). */
    public var scanInterval: Duration = 200.milliseconds

    /** Lease duration per claimed queue item. Defaults to 30 seconds (matching [QueuePoller]). */
    public var leaseDuration: Duration = 30.seconds

    /** Code-declared queue consumer specs registered on [QueuePoller]. */
    public val specs: MutableList<QueueSpec<*>> = mutableListOf()
}

internal fun installSchedulePoller(
    application: Application,
    journal: Journal,
    schedules: SchedulesConfig,
): (ClaimedSchedule) -> Unit {
    require(schedules.scanInterval.isPositive()) {
        "Suspendo schedules `scanInterval` must be positive, got ${schedules.scanInterval}"
    }
    check(journal is ScheduleJournal) {
        "Suspendo schedules require a journal implementing dev.suspendo.core.ScheduleJournal " +
            "(${journal::class.qualifiedName} does not) — use a capable backend or remove the schedules block"
    }
    val specs = schedules.specs.toList()
    val handlers = schedules.handlers.toMap()
    val seen = HashSet<ScheduleId>(specs.size)
    for (spec in specs) {
        require(seen.add(spec.id)) { "Suspendo schedules contains duplicate schedule id '${spec.id}'" }
        require(spec.id in handlers) { "Suspendo schedule '${spec.id}' has no registered handler" }
    }

    val scope = createPollerScope(application, "suspendo-schedule-poller", "Suspendo schedule poller failed")
    val poller = SchedulePoller(journal, Clock.system, schedules.scanInterval.toJavaDuration(), handlers)
    application.bindPollerLifecycle(scope, SuspendoSchedulePollerJobKey) {
        if (specs.isNotEmpty()) runBlocking { CoreSuspendo.applySchedules(journal, specs) }
        scope.launch {
            while (isActive) {
                runCatching { poller.pollOnce() }.onFailure { cause ->
                    if (cause is CancellationException) throw cause
                    application.log.error("Suspendo schedule tick failed", cause)
                }
                delay(schedules.scanInterval)
            }
        }
    }
    return { tick ->
        if (tick.scheduleId in handlers) {
            scope.launch {
                runCatching { poller.executeClaimed(tick) }.onFailure { cause ->
                    if (cause is CancellationException) throw cause
                    application.log.error("Suspendo triggered schedule tick failed", cause)
                }
            }
        }
    }
}

internal fun installSignalPoller(application: Application, journal: Journal, signals: SignalsConfig) {
    require(signals.scanInterval.isPositive()) {
        "Suspendo signals `scanInterval` must be positive, got ${signals.scanInterval}"
    }
    val resume = checkNotNull(signals.resume) {
        "Suspendo signals require a `resume` callback — set `resume = { wait -> ... }` inside signals { ... } or remove the signals block"
    }
    check(journal is SignalJournal) {
        "Suspendo signals require a journal implementing dev.suspendo.core.SignalJournal " +
            "(${journal::class.qualifiedName} does not) — use a capable backend or remove the signals block"
    }

    val scope = createPollerScope(application, "suspendo-signal-poller", "Suspendo signal resumption failed")
    val poller = SignalPoller(journal, Clock.system, signals.scanInterval.toJavaDuration()) { wait ->
        scope.launch { resume(wait) }
    }
    application.bindPollerLifecycle(scope, SuspendoSignalPollerJobKey) { poller.start(scope) }
}

internal fun installQueuePoller(application: Application, journal: Journal, queues: QueuesConfig) {
    require(queues.scanInterval.isPositive()) {
        "Suspendo queues `scanInterval` must be positive, got ${queues.scanInterval}"
    }
    require(queues.leaseDuration.isPositive()) {
        "Suspendo queues `leaseDuration` must be positive, got ${queues.leaseDuration}"
    }
    check(journal is QueueJournal) {
        "Suspendo queues require a journal implementing dev.suspendo.core.QueueJournal " +
            "(${journal::class.qualifiedName} does not) — use a capable backend or remove the queues block"
    }

    val scope = createPollerScope(application, "suspendo-queue-poller", "Suspendo queue poller failed")
    val poller = QueuePoller(
        journal = journal,
        queues = queues.specs.toList(),
        leaseDuration = queues.leaseDuration.toJavaDuration(),
        clock = Clock.system,
        scanInterval = queues.scanInterval.toJavaDuration(),
    )
    application.bindPollerLifecycle(scope, SuspendoQueuePollerJobKey) {
        scope.launch {
            while (isActive) {
                runCatching { poller.pollOnce() }.onFailure { cause ->
                    if (cause is CancellationException) throw cause
                    application.log.error("Suspendo queue poll failed", cause)
                }
                delay(queues.scanInterval)
            }
        }
    }
}

internal fun createPollerScope(application: Application, name: String, errorMsg: String): CoroutineScope = CoroutineScope(
    SupervisorJob() +
        CoroutineName(name) +
        CoroutineExceptionHandler { _, throwable ->
            if (throwable !is CancellationException) application.log.error(errorMsg, throwable)
        },
)

internal fun Application.bindPollerLifecycle(
    scope: CoroutineScope,
    key: AttributeKey<Job>,
    startJob: () -> Job,
) {
    monitor.subscribe(ApplicationStarted) { attributes.put(key, startJob()) }
    monitor.subscribe(ApplicationStopping) { attributes.getOrNull(key)?.cancel() }
    monitor.subscribe(ApplicationStopped) { scope.cancel() }
}
