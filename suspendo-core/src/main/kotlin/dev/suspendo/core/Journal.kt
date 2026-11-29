package dev.suspendo.core

/** Identifies one logical workflow run across crashes and restarts. */
@JvmInline
public value class WorkflowId(public val value: String) {
    override fun toString(): String = value
}

/** Identifies one step inside a workflow run; steps are unique by name. */
public data class StepRef(public val workflowId: WorkflowId, public val name: String)

public enum class StepStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

/**
 * Journal-recorded outcome of a step. [Completed] carries the serialized
 * result payload (design notes, open question 1: payload vs memo-only).
 */
public sealed interface StepOutcome {
    public data class Completed(public val payload: String?) : StepOutcome
    public data class Failed(public val message: String?, public val retryable: Boolean) : StepOutcome
}

/**
 * Append-only step journal (design notes, D3). "A step completes exactly once"
 * is guaranteed by the backend via a transactional insert unique on [StepRef];
 * a duplicate [complete] must never overwrite an existing [StepOutcome.Completed].
 */
public interface Journal {
    /** Returns the recorded outcome of the step, if it already completed or failed. */
    public suspend fun lookup(ref: StepRef): StepOutcome?

    public suspend fun markRunning(ref: StepRef)

    public suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed)

    public suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed)
}
