package dev.suspendo.spring

import dev.suspendo.core.Journal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.apache.commons.logging.LogFactory
import org.springframework.context.SmartLifecycle
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Spring lifecycle adapter for the Suspendo workers (slice 1 of the Spring
 * integration): a [SmartLifecycle] that starts the worker coroutines at
 * context refresh and stops them with drain-aware shutdown semantics — stop
 * pulling new work, wait for in-flight work (bounded), release. Mirrors the
 * ktor plugin's `ApplicationStarted`/`ApplicationStopping` wiring.
 *
 * Phase decision — [getPhase] returns [SmartLifecycle.DEFAULT_PHASE]
 * (`Integer.MAX_VALUE`), deliberately the highest conventional phase.
 * Spring stops `SmartLifecycle` beans in *descending* phase order, and the
 * web-server lifecycles an application typically runs below it sit at
 * `SmartLifecycle.DEFAULT_PHASE - 1024` (graceful shutdown) and
 * `DEFAULT_PHASE - 2048` (server stop) in Spring Boot (verified against
 * `WebServerApplicationContext`). Workers therefore drain *before* the web
 * layer begins shutting down: no worker keeps polling into a dying process,
 * and because the drain is bounded by [SuspendoSettings.drainTimeout], the
 * context can never hang on us. The trade-off — HTTP requests arriving during
 * our drain may enqueue steps whose workers are already winding down — is
 * safe by the journal protocol (the step engine replays unfinished steps on
 * the next start), only wasteful.
 *
 * `stop` blocks the caller for up to [SuspendoSettings.drainTimeout] (the
 * suspend drain is bridged with `runBlocking`, like the ktor plugin's
 * handlers), then always calls [WorkerHost.close] — even after a timeout — so
 * no worker coroutine can outlive the context. Workers run in a dedicated
 * supervised scope, independent of any application coroutine context.
 */
public class SuspendoLifecycle(
    /**
     * The journal the workers would poll. Exposed for diagnostics; the wired
     * poll always reports "no work" (no adoption loop is wired — a host that
     * wants crash recovery runs `PostgresWorker` itself), so the workers
     * idle-poll exactly like the ktor plugin's host.
     */
    public val journal: Journal,
    private val settings: SuspendoSettings,
    private val poll: suspend () -> Boolean = { false },
    private val pollers: SuspendoPollers = SuspendoPollers(),
) : SmartLifecycle {

    private val host: PollingWorkerHost = PollingWorkerHost(workerCount = settings.workers, poll = poll)
    private val running = AtomicBoolean(false)
    private var pollerScope: CoroutineScope? = null

    /** Job of the hosted `SchedulePoller` scan loop, when configured; internal for tests. */
    internal var schedulePollerJob: Job? = null
        private set

    /** Job of the hosted `SignalPoller` scan loop, when configured; internal for tests. */
    internal var signalPollerJob: Job? = null
        private set

    /** Job of the hosted `QueuePoller` scan loop, when configured; internal for tests. */
    internal var queuePollerJob: Job? = null
        private set

    /** Job of the hosted [SuspendoRetentionPruner] prune loop, when configured; internal for tests. */
    internal var retentionPrunerJob: Job? = null
        private set

    override fun start() {
        if (!running.compareAndSet(false, true)) return
        host.start()
        val hasPollerTasks = listOfNotNull(
            pollers.schedulePoller,
            pollers.signalPoller,
            pollers.queuePoller,
            pollers.retentionPruner,
        ).isNotEmpty()
        if (hasPollerTasks) {
            val scope = CoroutineScope(
                SupervisorJob() +
                    CoroutineName("suspendo-pollers") +
                    CoroutineExceptionHandler { _, throwable ->
                        if (throwable !is CancellationException) {
                            log.error("Suspendo poller task failed", throwable)
                        }
                    },
            )
            pollerScope = scope
            schedulePollerJob = pollers.schedulePoller?.start(scope)
            signalPollerJob = pollers.signalPoller?.start(scope)
            queuePollerJob = pollers.queuePoller?.start(scope)
            retentionPrunerJob = pollers.retentionPruner?.start(scope)
        }
    }

    override fun stop() {
        if (!running.compareAndSet(true, false)) {
            // Not started, or already stopped — SmartLifecycle allows stop
            // without a prior start. No-op; the default stop(callback) still
            // runs its callback because it delegates here.
            return
        }
        // The retention prune loop is cancelled first, before the other pollers
        // and the worker drain (issue #120): no prune runs against a draining context.
        retentionPrunerJob?.cancel()
        schedulePollerJob?.cancel()
        signalPollerJob?.cancel()
        queuePollerJob?.cancel()
        val result = runBlocking { host.drain(settings.drainTimeout) }
        if (result == DrainResult.TimedOut) {
            log.warn(
                "Suspendo drain timed out after ${settings.drainTimeout} — in-flight workers were cancelled"
            )
        }
        host.close()
        pollerScope?.cancel()
    }

    override fun isRunning(): Boolean = running.get()

    override fun isAutoStartup(): Boolean = true

    override fun getPhase(): Int = SmartLifecycle.DEFAULT_PHASE

    /** Jobs of the launched workers; internal, for tests and diagnostics. */
    internal fun workerJobs(): List<Job> = host.workerJobs()

    /** Whether draining has begun; internal, for tests. */
    internal fun isDraining(): Boolean = host.isDraining()

    private companion object {
        private val log = LogFactory.getLog(SuspendoLifecycle::class.java)
    }
}
