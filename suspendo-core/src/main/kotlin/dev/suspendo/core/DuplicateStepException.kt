package dev.suspendo.core

/**
 * Thrown when one workflow invocation registers the same step name twice
 * (see [WorkflowContext.step]) — the journal is keyed by
 * ([WorkflowId], step name), so a duplicate name would make records
 * ambiguous. A step name re-registered by a *replay* of the same workflow is
 * not a duplicate: every invocation tracks its own step names.
 */
public class DuplicateStepException(
    public val workflowId: WorkflowId,
    public val stepName: String,
) : IllegalStateException(
    "Duplicate step name '$stepName' in workflow '$workflowId' — step names must be unique per workflow run",
)
