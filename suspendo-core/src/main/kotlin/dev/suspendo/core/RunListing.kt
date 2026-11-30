package dev.suspendo.core

import java.time.Instant

/**
 * One listed workflow run: the observability view of a run's journaled state
 * (issue #26). A projection of the journal rows of one [WorkflowId] —
 * [statusCounts] mirrors the [StepStatusCounts] convention (only statuses
 * with rows appear), while [lastActivityAt] and the lease pair carry the
 * backend's own clock and worker identity, so every field except
 * [workflowId] is nullable for backends that cannot answer it honestly.
 */
public data class RunSummary(
    /** The listed workflow run. */
    public val workflowId: WorkflowId,

    /** Stored step rows per status; statuses without rows are absent, not zero. */
    public val statusCounts: Map<StepStatus, Int>,

    /**
     * When the run's journal state was last written, in the backend's clock;
     * `null` when the backend records no timestamps (the in-memory journals
     * store outcomes only) — `PostgresJournal` reports database time.
     */
    public val lastActivityAt: Instant?,

    /**
     * Worker identity holding the run's active lease, rendered as a plain
     * string (core has no worker type); `null` when the run holds no
     * unexpired lease or the backend has no leases.
     */
    public val leasedBy: String?,

    /**
     * When the run's active lease expires, in the backend's clock; `null`
     * when unleased ([leasedBy] is then also `null`).
     */
    public val leaseUntil: Instant?,
)

/**
 * Optional read capability for observability/admin tooling: lists the
 * workflow runs a journal currently stores (issue #26).
 *
 * Deliberately **not** part of the [Journal] protocol — the same reasoning as
 * [StepStatusCounts] (issue #20): run listing is a read-side concern only
 * admin tooling needs, and its lease/timestamp fields are backend-defined
 * (the in-memory journals record neither timestamps nor leases, so they
 * cannot answer them honestly). Journals that can answer implement this
 * interface; consumers (admin endpoints, the metrics page) bind only when
 * the capability is present and fail fast at the call site otherwise.
 *
 * Storage backends implementing this capability are pinned by the shared
 * contract spec (`AbstractRunListingContract` in suspendo-test).
 */
public interface RunListing {

    /**
     * Lists every workflow run with journaled rows, ordered deterministically
     * by [RunSummary.workflowId] ascending — the stable order admin tooling
     * renders. Only runs with at least one durable row appear: pure lease
     * state (a step marked running in a journal that records nothing durable)
     * does not create a run, mirroring [StepStatusCounts.statusCounts].
     */
    public suspend fun runs(): List<RunSummary>
}
