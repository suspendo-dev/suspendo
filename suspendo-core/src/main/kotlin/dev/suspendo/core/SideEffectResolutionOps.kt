package dev.suspendo.core

/**
 * Outcome of an operator side-effect resolution operation
 * ([SideEffectResolutionOps.resolveCompleted], [SideEffectResolutionOps.resolveFailed],
 * or [SideEffectResolutionOps.allowRetry], design notes D12).
 */
public enum class SideEffectResolutionResult {
    /** The resolution was applied to the persisted `INTENT_RECORDED` row. */
    RESOLVED,

    /** No side-effect row exists for the given [StepRef]. */
    NOT_FOUND,

    /**
     * The side-effect row is no longer in [SideEffectStatus.INTENT_RECORDED]
     * (already `COMPLETED` or `FAILED`); resolution only applies to unknown-outcome rows.
     */
    ALREADY_RESOLVED,

    /**
     * The workflow run currently holds an unexpired worker lease; mutating its
     * side-effect state while a worker is actively running it is refused rather
     * than racing with the in-flight worker.
     */
    LIVE_LEASE,
}

/**
 * Optional backend capability for operator/reconciler inspection and lease-guarded
 * resolution of unknown-outcome (`INTENT_RECORDED`) side-effect rows (design notes, D12).
 *
 * Deliberately separate from [Journal] and [SideEffectJournal] — the same optional-capability
 * pattern as [AdminWriteOps], [RunListing], and [StepStatusCounts]. Backends that support
 * side effects (`PostgresJournal`, `SqliteJournal`, testkit `InMemoryJournal`) implement this
 * interface; consumers (Ktor admin routes, `suspendo-micrometer`) bind only when the
 * capability is present (HTTP 501 / fail-fast [UnsupportedOperationException] otherwise).
 */
public interface SideEffectResolutionOps {

    /**
     * Lists every persisted side effect currently in [SideEffectStatus.INTENT_RECORDED],
     * ordered oldest-first (`updated_at ASC, workflow_id ASC, step_name ASC`).
     */
    public suspend fun listUnknownSideEffects(): List<SideEffectRecord>

    /**
     * Counts persisted side effects currently in [SideEffectStatus.INTENT_RECORDED] —
     * the read side behind the `suspendo.sideeffects.unknown` Micrometer gauge.
     */
    public suspend fun countUnknownSideEffects(): Int

    /**
     * Lease-guarded operator resolution marking an `INTENT_RECORDED` row at [ref] as
     * [SideEffectStatus.COMPLETED] with [payload] after out-of-band verification that the
     * remote side effect succeeded.
     *
     * Returns [SideEffectResolutionResult.NOT_FOUND] if no row exists,
     * [SideEffectResolutionResult.ALREADY_RESOLVED] if the row is already `COMPLETED` or
     * `FAILED`, [SideEffectResolutionResult.LIVE_LEASE] if [ref]'s workflow currently holds
     * an unexpired worker lease, or [SideEffectResolutionResult.RESOLVED] once applied.
     */
    public suspend fun resolveCompleted(ref: StepRef, payload: String?): SideEffectResolutionResult

    /**
     * Lease-guarded operator resolution marking an `INTENT_RECORDED` row at [ref] as
     * [SideEffectStatus.FAILED] with [message] after out-of-band verification that the
     * remote side effect did not commit and should fail the workflow on replay.
     *
     * Guarded identically to [resolveCompleted].
     */
    public suspend fun resolveFailed(ref: StepRef, message: String?): SideEffectResolutionResult

    /**
     * Lease-guarded operator resolution clearing an `INTENT_RECORDED` row at [ref] after
     * out-of-band verification that the remote side effect never executed, so the next
     * workflow replay registers a fresh intent and executes the block once.
     *
     * Guarded identically to [resolveCompleted] — never deletes a `COMPLETED` or `FAILED` row.
     */
    public suspend fun allowRetry(ref: StepRef): SideEffectResolutionResult
}
