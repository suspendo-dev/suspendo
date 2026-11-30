package dev.suspendo.core

/**
 * Thrown when one workflow invocation registers the same timer name twice
 * (see [WorkflowContext.delayUntil]) — the journal keys timers by
 * ([WorkflowId], timer name), so a duplicate name would make records
 * ambiguous, mirroring [DuplicateStepException]. A timer name re-registered
 * by a *replay* of the same workflow is not a duplicate: every invocation
 * tracks its own names.
 */
public class DuplicateTimerException(
    public val workflowId: WorkflowId,
    public val timerName: String,
) : IllegalStateException(
    "Duplicate timer name '$timerName' in workflow '$workflowId' — timer names must be unique per workflow run",
)
