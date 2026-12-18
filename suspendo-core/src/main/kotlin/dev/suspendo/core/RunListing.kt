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
 * Optional filters for [RunListing.runs] (issue #287) — the additive,
 * defaulted shape of the #136 `listQueueItems` limit applied to the cross-run
 * listing: [since] is a keyset cursor on [RunSummary.lastActivityAt] (only
 * runs whose last activity is **strictly after** the cursor are listed, so
 * re-fetching with the last row's own `lastActivityAt` never repeats it) and
 * [limit] bounds the row count.
 *
 * Both fields are applied **inside the backend query** by every SQL backend
 * (`HAVING max(updated_at) > ?` / `LIMIT ?`) — a bounded or cursor-filtered
 * listing never materializes the unbounded result only to trim it. `null` —
 * the default for each field — keeps the corresponding behavior unfiltered,
 * so `RunListFilter()` reproduces the unfiltered `runs()` answer exactly.
 *
 * A non-positive [limit] fails fast with [IllegalArgumentException], naming
 * the parameter and the offending value (the #136 convention). A backend that
 * records no timestamps (the in-memory journals) cannot date any run past the
 * cursor and honestly lists nothing for a non-null [since] — it can never
 * fabricate a `lastActivityAt` to judge the cursor against.
 */
public data class RunListFilter(
    /** List only runs whose [RunSummary.lastActivityAt] is strictly after this instant. */
    public val since: Instant? = null,

    /** Return at most the first [limit] rows of the documented order; `null` — unbounded. */
    public val limit: Int? = null,
) {
    init {
        require(limit == null || limit > 0) { "limit must be positive when given, got $limit" }
    }
}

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
     *
     * [filter] narrows the listing (issue #287) and is applied **by the
     * backend query**, never by trimming an unbounded result: the cursor
     * ([RunListFilter.since]) and the row cap ([RunListFilter.limit]) bound
     * the scan itself. The default [RunListFilter] — every field `null` —
     * keeps the unchanged unfiltered listing, so existing calls bind without
     * source or behavior change. Limited and cursor-filtered listings return
     * the first rows of that same deterministic order, which is what makes
     * keyset pagination (`since =` the previous page's last
     * [RunSummary.lastActivityAt]) walk the listing without gaps or repeats.
     */
    public suspend fun runs(filter: RunListFilter = RunListFilter()): List<RunSummary>
}
