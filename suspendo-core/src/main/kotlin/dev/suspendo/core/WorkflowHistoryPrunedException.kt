package dev.suspendo.core

/**
 * Typed failure of a workflow invocation whose journal history vanished
 * mid-replay (design notes, D20 — the guarded replay start; issue #140).
 *
 * Until an invocation's first [Journal.markRunning] makes the run-header the
 * prune-excluded `RUNNING`, the engine touches the header
 * ([Journal.touchWorkflowHeader]) before every journaled access. A touch that
 * finds **no** header row after the invocation had already observed the run's
 * history means the history this invocation still trusts was pruned mid-replay:
 * continuing would write over the emptied journal and resurrect a live header
 * whose completed steps are gone — the exact double-execution replay exists to
 * prevent. The invocation therefore aborts with this exception and never
 * writes, mirroring [QueueItemPrunedException] ("vanished after seen" is a
 * typed failure, never a silent continuation). The id itself is free: a later
 * invocation started after the prune committed is a clean first run.
 */
public class WorkflowHistoryPrunedException(
    public val workflowId: WorkflowId,
) : SuspendoException(
    "workflow $workflowId was pruned while its invocation was replaying; the run's history was observed " +
        "and is now gone, so the invocation aborts without writing (D20, the guarded replay start)",
)
