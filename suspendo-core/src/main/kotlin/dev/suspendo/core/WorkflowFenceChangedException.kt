package dev.suspendo.core

/**
 * Typed failure of a workflow invocation the admin fence locked out (issue
 * #223 — the kill-vs-stale-writer race, D20's second race): the run header's
 * monotone `fence` moved — an [AdminWriteOps] write (a `kill` or a `retry`)
 * committed — after this invocation first observed the run, so the
 * invocation's journaled step writes are refused and it aborts instead of
 * writing over the admin verdict. A killed run stays dead: the operator's
 * verdict outranks a writer whose lease expired mid-flight; the legitimate
 * path back is re-adoption — a fresh invocation (a worker's next claim after
 * an admin `retry`) anchors at the new fence and runs.
 *
 * Mirrors [WorkflowHistoryPrunedException] ("vanished after seen" is a typed
 * failure, never a silent continuation): the stale write is refused at the
 * guard — no per-statement SQL, one fence check per journaled step write.
 */
public class WorkflowFenceChangedException(
    public val workflowId: WorkflowId,
) : SuspendoException(
    "workflow $workflowId changed hands after this invocation first observed it (an admin kill or retry " +
        "committed); the admin verdict stands, and the invocation aborts without writing — re-adopt or " +
        "retry the run",
)
