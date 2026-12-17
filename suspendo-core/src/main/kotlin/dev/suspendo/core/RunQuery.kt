package dev.suspendo.core

import java.time.Instant

/**
 * One run-header row as [RunQuery] answers it: the workflow-level verdict,
 * the instant of the last header write — the field an operator correlating a
 * kill or retry needs — and the monotone admin fence (issue #223, the D20
 * amendment's counter).
 */
public data class RunSnapshotHeader(
    public val status: StepStatus,
    public val updatedAt: Instant,
    public val fence: Long,
)

/**
 * One step row of a [RunSnapshot] — **without the payload**: the snapshot is
 * the observability view, and step results stay behind the journal handles
 * ([Suspendo.readStepResult] reads one typed result on demand). Nullable
 * fields mirror the recorded row: [retryable]/[errorMessage] are failure
 * detail (absent on RUNNING/COMPLETED rows), [schemaHash] is the D10 v2
 * fingerprint (`null` on a pre-guardrail row), and [updatedAt] is `null` for
 * a backend that records no per-row timestamps (the in-memory journals).
 */
public data class RunStepRow(
    public val name: String,
    public val status: StepStatus,
    public val attempt: Int,
    public val retryable: Boolean?,
    public val errorMessage: String?,
    public val schemaHash: String?,
    public val updatedAt: Instant?,
)

/**
 * The typed per-run snapshot [RunQuery.queryRun] answers (design notes, D24):
 * the header ([`null`][RunSnapshot.header] for a headerless legacy run whose
 * child rows exist), the payload-less step rows, the run's `SCHEDULED` timers
 * and its open `WAITING` signal/update waits (an update wait **is** a signal
 * wait; resolved and timed-out waits are history behind the existing
 * handles). Rows are ordered by name within each list. A run cannot hold more
 * rows than the distinct names its body declared (name-keyed primary keys),
 * so the listing is bounded by construction.
 */
public data class RunSnapshot(
    public val workflowId: WorkflowId,
    public val header: RunSnapshotHeader?,
    public val steps: List<RunStepRow>,
    public val pendingTimers: List<TimerRecord>,
    public val openWaits: List<SignalWaitRecord>,
)

/**
 * Optional read capability answering one typed per-run snapshot (design
 * notes, D24; issue #277) — "which steps completed, which is running, which
 * timers are pending, which waits are open, is the run terminal?" in one
 * call, for an HTTP handler, webhook, or dashboard that is **not** the
 * workflow.
 *
 * Deliberately **not** part of the [Journal] protocol and **not** an
 * extension of [RunListing]: the snapshot is per-run and multi-table (header
 * plus the step, timer, and wait tables), and forcing every listed row of the
 * global listing to carry per-run detail would tax call sites that never
 * asked for it. Journals that can answer implement this interface; consumers
 * bind only when the capability is present and fail fast at the call site
 * otherwise (`Suspendo.queryRun`).
 *
 * Deliberately **read-only**: a query never touches the workflow header — a
 * touch would reset the retention clock (D20 cost (b)), so every dashboard
 * poll would keep closed runs alive forever. Reads are never fence-checked
 * (a stale read cannot resurrect anything, D20 amendment); a prune committing
 * mid-snapshot surfaces as a partial view (a terminal header beside some
 * already-deleted children) or `null` on the next call. `null` means
 * **never started**: no header and no child rows.
 *
 * Storage backends implementing this capability are pinned by the shared
 * contract spec (`AbstractRunQueryContract` in suspendo-test).
 */
public interface RunQuery {

    /**
     * Returns the current snapshot of [workflowId]'s journaled state, or
     * `null` when the id was never started (no header and no child rows).
     * Reads are primary-key-prefix scans over the existing tables; the read
     * never mutates anything.
     */
    public suspend fun queryRun(workflowId: WorkflowId): RunSnapshot?
}
