package dev.suspendo.core

import java.time.Instant

/** Lifecycle status of a write-ahead side-effect journal row (design notes, D12). */
public enum class SideEffectStatus {
    /** Intent and idempotency key durably recorded before the external call; outcome unknown. */
    INTENT_RECORDED,

    /** External call succeeded; terminal and never overwritten. */
    COMPLETED,

    /** External call was definitively recorded or resolved as failed. */
    FAILED,
}

/** Journal-recorded state of one side effect (`(workflowId, stepName)`, design notes D12). */
public data class SideEffectRecord(
    public val ref: StepRef,
    public val idempotencyKey: String,
    public val status: SideEffectStatus,
    public val payload: String? = null,
    public val errorMessage: String? = null,
    public val createdAt: Instant? = null,
)

/**
 * Result of [SideEffectJournal.recordIntent]: [created] is `true` for the first writer
 * (safe to dispatch the external call) and `false` when a record already existed on
 * replay or race, carrying the canonical persisted [record] and its original key.
 */
public data class IntentRegistration(
    public val record: SideEffectRecord,
    public val created: Boolean,
)

/**
 * Optional backend capability for write-ahead side-effect journaling (design notes, D12).
 *
 * Deliberately separate from [Journal] — the same optional-capability pattern as
 * [AdminWriteOps], [RunListing], and [StepStatusCounts]. Calling [WorkflowContext.sideEffect]
 * on a backend that does not implement this interface fails fast with
 * [UnsupportedOperationException] rather than silently downgrading to at-least-once.
 */
public interface SideEffectJournal {

    /** Returns the recorded side-effect state for [ref], or `null` if no intent was written. */
    public suspend fun lookupSideEffect(ref: StepRef): SideEffectRecord?

    /**
     * Atomically inserts an [SideEffectStatus.INTENT_RECORDED] row for [ref] with
     * [idempotencyKey] if absent, and returns the committed record.
     *
     * Returns `created = true` for the first writer and `created = false` with the existing
     * canonical record (preserving its original `idempotencyKey`) on replay or race.
     */
    public suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration

    /**
     * Guarded transition to [SideEffectStatus.COMPLETED] with [payload]. Terminal: an
     * existing [SideEffectStatus.COMPLETED] record is never overwritten.
     */
    public suspend fun completeSideEffect(ref: StepRef, payload: String?)

    /**
     * Records a definitively known failure for [ref] with [message]. Leaves an existing
     * [SideEffectStatus.COMPLETED] record untouched.
     */
    public suspend fun failSideEffect(ref: StepRef, message: String?)
}

/** Recovery policy when a [WorkflowContext.sideEffect] has an intent without a recorded outcome (D12). */
public enum class SideEffectRecoveryPolicy {
    /**
     * Default (fail-closed, at-most-once execution safety): refuse automatic re-execution
     * and throw [SideEffectOutcomeUnknownException] with the persisted idempotency key.
     */
    FAIL_WITH_MANUAL_RESOLUTION,

    /**
     * Opt-in: the workflow author declares that the remote API deduplicates requests by
     * the persisted idempotency key within the recovery window; replay and configured
     * retries re-execute the block with that same persisted key.
     */
    IDEMPOTENT_RETRY,
}

/**
 * Thrown when a [WorkflowContext.sideEffect] under
 * [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION] has a recorded intent
 * ([SideEffectStatus.INTENT_RECORDED]) whose remote outcome is unknown.
 *
 * Carries [workflowId], [stepName], and the persisted [idempotencyKey] so an operator or
 * reconciler can check remote state out-of-band without risking a silent double-effect.
 */
public class SideEffectOutcomeUnknownException(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val idempotencyKey: String,
    cause: Throwable? = null,
) : SuspendoException(
    "Side effect '$stepName' in workflow '$workflowId' has recorded intent " +
        "(idempotencyKey='$idempotencyKey') with unknown outcome; manual or " +
        "reconciler resolution required",
    cause,
)

/**
 * Thrown on replay when a [WorkflowContext.sideEffect] record has been definitively
 * recorded or resolved as [SideEffectStatus.FAILED].
 */
public class SideEffectFailedException(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val idempotencyKey: String,
    public val errorMessage: String? = null,
) : SuspendoException(
    "Side effect '$stepName' in workflow '$workflowId' (idempotencyKey='$idempotencyKey') " +
        "is recorded as FAILED" + (errorMessage?.let { ": $it" } ?: ""),
)
