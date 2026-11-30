package dev.suspendo.core

/**
 * Control-flow signal thrown by [WorkflowContext.delayUntil] when the timer
 * has not fired yet (design notes, D4): the current run invocation **ends
 * here** — nothing is parked, no coroutine sleeps. The timer poller (or any
 * later replay after the deadline has passed) re-invokes the workflow, which
 * continues past the sleep by the normal journal rules.
 *
 * Host code that runs workflows handles this at the invocation boundary:
 * catch it, log it, move on — the scheduled timer record in the [Journal] is
 * what wakes the run. Not an error: a yielded run is the expected outcome of
 * a workflow that slept.
 *
 * Intentionally does **not** extend [SuspendoException]: yielding for a
 * durable sleep is internal control flow (analogous to
 * `kotlinx.coroutines.CancellationException`), not a library failure. Keeping
 * it outside the [SuspendoException] hierarchy ensures that user error
 * handlers catching [SuspendoException] never accidentally swallow a healthy
 * durable sleep.
 */
public class WorkflowYieldedException(
    public val workflowId: WorkflowId,
    public val timer: TimerRef,
) : RuntimeException(
    "Workflow '$workflowId' yielded at timer '${timer.name}' — resumes when the timer fires",
)
