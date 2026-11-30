package dev.suspendo.core

/**
 * Optional read capability for observability: counts the step rows a journal
 * currently stores, by [StepStatus] (issue #20).
 *
 * Deliberately **not** part of the [Journal] protocol: counting rows is a
 * read-side concern only observability needs, and its semantics are
 * backend-defined — the in-memory journals do not durably record
 * [StepStatus.RUNNING] at all (RUNNING is lease state, design notes D5),
 * while `PostgresJournal` counts real table rows. Making it protocol would
 * force every backend (SQLite and friends) to implement counts it may not be
 * able to answer honestly. Journals that can answer implement this interface;
 * consumers (the `suspendo-micrometer` gauges) bind only when the capability
 * is present and fail fast at the call site otherwise.
 *
 * Storage backends implementing this capability are pinned by the shared
 * contract spec (`AbstractStepStatusCountsContract` in suspendo-test).
 */
public interface StepStatusCounts {

    /**
     * Returns the number of stored step rows per status, with SQL
     * `GROUP BY` semantics: only statuses that currently have rows appear in
     * the map — a status with no rows is absent, not zero. Counts reflect the
     * journal's durable view; a completed re-attempt moves its row to
     * [StepStatus.COMPLETED] exactly as [Journal.complete] does.
     */
    public suspend fun statusCounts(): Map<StepStatus, Int>
}
