package dev.suspendo.core

/**
 * Typed cause of a [WorkflowYieldedException] (design notes, D4 + D17).
 *
 * Both durable sleeps ([WorkflowContext.delayUntil]) and durable signal waits
 * ([WorkflowContext.awaitSignal] / [WorkflowContext.awaitSignalOrNull]) suspend
 * a workflow run by journaling a wait record and unwinding the invocation with
 * zero parked coroutines. Exhaustive `when (yielded.reason)` dispatch lets
 * hosts and tests distinguish timer yields from signal yields on one channel.
 */
public sealed interface YieldReason {

    /** The workflow yielded on a durable sleep scheduled at [timer] (D4). */
    public data class Timer(public val timer: TimerRef) : YieldReason

    /** The workflow yielded waiting for signal [signalName] at [wait] (D17). */
    public data class Signal(
        public val wait: SignalWaitRef,
        public val signalName: String = wait.waitName,
    ) : YieldReason
}

private fun YieldReason.describe(workflowId: WorkflowId): String = when (this) {
    is YieldReason.Timer ->
        "Workflow '$workflowId' yielded at timer '${timer.name}' — resumes when the timer fires"
    is YieldReason.Signal ->
        "Workflow '$workflowId' yielded waiting for signal '$signalName' at wait '${wait.waitName}' " +
            "— resumes when the signal arrives"
}

/**
 * Control-flow signal thrown when a workflow suspends at a durable wait — a
 * timer via [WorkflowContext.delayUntil] (D4) or an external signal via
 * [WorkflowContext.awaitSignal] / [WorkflowContext.awaitSignalOrNull] (D17):
 * the current run invocation **ends here** — nothing is parked, no coroutine
 * sleeps. A poller ([TimerPoller] / [SignalPoller]) or any later replay
 * re-invokes the workflow once the condition is met, continuing past the wait
 * by the normal journal rules.
 *
 * Host code that runs workflows handles this at the invocation boundary:
 * catch it, log it, move on — the persisted wait record in the [Journal] is
 * what wakes the run. Not an error: a yielded run is the expected outcome of
 * a workflow that suspended.
 *
 * Intentionally does **not** extend [SuspendoException]: yielding for a
 * durable wait is internal control flow (analogous to
 * `kotlinx.coroutines.CancellationException`), not a library failure. Keeping
 * it outside the [SuspendoException] hierarchy ensures that user error
 * handlers catching [SuspendoException] never accidentally swallow a healthy
 * durable sleep or signal wait.
 */
public class WorkflowYieldedException(
    public val workflowId: WorkflowId,
    public val reason: YieldReason,
) : RuntimeException(reason.describe(workflowId)) {

    /** Convenience constructor for durable-sleep yields ([YieldReason.Timer]). */
    public constructor(workflowId: WorkflowId, timer: TimerRef) : this(workflowId, YieldReason.Timer(timer))

    /**
     * The timer that caused this yield, or `null` when [reason] is not a
     * [YieldReason.Timer] (for example, a [YieldReason.Signal] wait).
     */
    public val timer: TimerRef?
        get() = (reason as? YieldReason.Timer)?.timer
}
