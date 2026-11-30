package dev.suspendo.ktor

import kotlin.time.Duration

/**
 * Outcome of a bounded [WorkerHost.drain].
 */
public enum class DrainResult {

    /**
     * Every worker exited cleanly: in-flight work finished, and no new work
     * was pulled after draining began.
     */
    Drained,

    /**
     * The drain timeout elapsed while work was still in flight. Workers hold
     * in-flight work — call [WorkerHost.close] to release them. The [Suspendo]
     * plugin always closes after a drain, bounded or not.
     */
    TimedOut,
}

/**
 * Host of the Suspendo worker coroutines (design notes, D6 — lifecycle-aware
 * workers). Exposes the start/drain/release hooks a host application needs to
 * shut down without interrupting mid-flight steps, in the shape of the
 * Kubernetes readiness/drain model:
 *
 * 1. [start] — launch the worker coroutines;
 * 2. [drain] — stop pulling new work, wait for in-flight work up to a timeout;
 * 3. [close] — release whatever remains.
 *
 * All three are idempotent: a host observing both Ktor's `ApplicationStopping`
 * and `ApplicationStopped` events may drain once and close twice without harm.
 * Reusing a host after [close] is not supported.
 */
public interface WorkerHost {

    /**
     * Launches the worker coroutines. Called once at application startup
     * (Ktor's `ApplicationStarted`, which fires after module installation and
     * before the engine accepts traffic), so workers exist before the first
     * request is served.
     */
    public fun start()

    /**
     * Stops pulling new work and waits for in-flight work to finish, bounded
     * by [timeout].
     *
     * A pull already in progress when draining begins is allowed to complete —
     * it *is* the in-flight work this method waits for. No pull starts after
     * draining begins, and none is running once [DrainResult.Drained] is
     * returned. Returns [DrainResult.TimedOut] if the timeout elapses first,
     * leaving in-flight work running until [close] cancels it.
     */
    public suspend fun drain(timeout: Duration): DrainResult

    /**
     * Releases the host: cancels every worker still running and tears down
     * the worker coroutine scope. Safe to call multiple times and after
     * [drain].
     */
    public fun close()
}
