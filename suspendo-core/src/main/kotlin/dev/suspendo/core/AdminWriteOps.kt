package dev.suspendo.core

/**
 * Outcome of an admin write operation ([AdminWriteOps.retry] or
 * [AdminWriteOps.kill]).
 */
public enum class AdminWriteResult {
    /** The operation was applied to the workflow run. */
    ACCEPTED,

    /** No journaled rows exist for the given workflow id. */
    NOT_FOUND,

    /**
     * The workflow run currently holds an unexpired worker lease; mutating it
     * while a worker is actively running it is refused rather than silently
     * overridden.
     */
    LIVE_LEASE,
}

/**
 * Optional write capability for admin tooling: retry or kill a workflow run
 * over the backend's lease primitives.
 *
 * Deliberately **not** part of the [Journal] protocol — the same reasoning as
 * [StepStatusCounts] (issue #20) and [RunListing] (issue #26): admin write
 * operations depend on backend lease state and are only needed when admin
 * endpoints are enabled. Backends that support leases (e.g. `PostgresJournal`)
 * implement this interface; backends without leases (e.g. `InMemoryJournal`)
 * do not, and admin routes answer write requests with HTTP 501.
 */
public interface AdminWriteOps {

    /**
     * Makes an orphaned or failed workflow run adoptable again by clearing its
     * lease and marking failed steps retryable. Completed steps are never
     * touched and stay skipped on replay.
     *
     * Refuses with [AdminWriteResult.LIVE_LEASE] if the run holds an unexpired
     * lease, or [AdminWriteResult.NOT_FOUND] if no rows exist for [workflowId].
     */
    public suspend fun retry(workflowId: WorkflowId): AdminWriteResult

    /**
     * Prevents further adoption of a workflow run by marking its non-completed
     * steps as non-retryable failures (`FAILED`, `retryable = false`) and
     * releasing any expired lease. Completed steps are never touched.
     *
     * Refuses with [AdminWriteResult.LIVE_LEASE] if the run holds an unexpired
     * lease, or [AdminWriteResult.NOT_FOUND] if no rows exist for [workflowId].
     */
    public suspend fun kill(workflowId: WorkflowId): AdminWriteResult
}
