package dev.suspendo.spring

import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Default [WorkerHost]: a fixed set of worker coroutines that politely poll
 * [poll] in a loop, running inside a dedicated supervised scope so a worker
 * failure never cancels its siblings and nothing leaks into the caller's
 * context. Same shape as the ktor plugin's host of the same name — the Spring
 * lifecycle and this implementation are deliberately parallel.
 *
 * The lifecycle constructs it with a poll that always reports "no work"
 * (constructed by [SuspendoSpringConfig]): no adoption loop is wired, so
 * these coroutines adopt nothing — a host that wants crash recovery runs
 * `PostgresWorker` (`suspendo-postgres`) itself. Swapping a real claim loop
 * in means replacing the poll construction site inside [SuspendoSpringConfig]
 * — the lifecycle wiring stays untouched.
 *
 * Error policy: [poll] implementations handle their own work failures; a poll
 * that throws anything other than `CancellationException` terminates only its
 * own worker — the supervisor keeps the siblings alive and [onWorkerError] is
 * notified.
 */
internal class PollingWorkerHost(
    private val workerCount: Int,
    private val poll: suspend () -> Boolean,
    private val pollInterval: Duration = DEFAULT_POLL_INTERVAL,
    private val onWorkerError: (Throwable) -> Unit = {},
) : WorkerHost {

    /** Loop phases: idle before [start], running while pulling, draining once drain began, closed once released. */
    private enum class State { IDLE, RUNNING, DRAINING, CLOSED }

    private val state = AtomicReference(State.IDLE)
    private val jobs = CopyOnWriteArrayList<Job>()

    private val scope = CoroutineScope(
        SupervisorJob() +
            CoroutineName("suspendo-worker") +
            CoroutineExceptionHandler { _, throwable -> onWorkerError(throwable) }
    )

    override fun start() {
        check(state.compareAndSet(State.IDLE, State.RUNNING)) { "Suspendo workers were already started" }
        repeat(workerCount) {
            jobs += scope.launch { pollingLoop() }
        }
    }

    private suspend fun pollingLoop() {
        while (state.get() == State.RUNNING) {
            val worked = poll()
            if (!worked) delay(pollInterval)
        }
    }

    override suspend fun drain(timeout: Duration): DrainResult {
        state.compareAndSet(State.RUNNING, State.DRAINING)
        return withTimeoutOrNull(timeout) {
            jobs.forEach { it.join() }
            DrainResult.Drained
        } ?: DrainResult.TimedOut
    }

    override fun close() {
        state.set(State.CLOSED)
        scope.cancel()
    }

    /** Jobs of the launched workers; internal, for tests and diagnostics. */
    internal fun workerJobs(): List<Job> = jobs.toList()

    /** Whether draining has begun (or the host was closed); internal, for tests. */
    internal fun isDraining(): Boolean = state.get() != State.IDLE && state.get() != State.RUNNING

    private companion object {
        /**
         * Idle cadence of the always-empty poll — deliberately modest; a
         * real claim loop (`PostgresWorker`) owns its own cadence and
         * replaces this.
         */
        val DEFAULT_POLL_INTERVAL: Duration = 100.milliseconds
    }
}
