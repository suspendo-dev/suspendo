package dev.suspendo.core

import java.time.Duration

/**
 * One first-run step completion the engine observed (design notes, M19;
 * issue #288) — the engine fact the `suspendo.step.duration` Micrometer
 * histogram is bound to. The engine carries no metrics dependency; hosts
 * subscribe through [Suspendo.workflow]'s `onStepCompleted` hook, which fires
 * once per **first-run** step completion, after the `Completed` outcome is
 * journaled and before the payload returns to the workflow body.
 *
 * The event never fires on replay: a completed record short-circuits the step
 * before the execution loop (the replay returns the recorded payload without
 * running [WorkflowContext.step]'s block), so re-invoking the same
 * [workflowId] adds no events — pinning that rule is what keeps the histogram
 * counting work, not replays. It never fires on failure either: a failed step
 * (retryable or exhausted) journals a `Failed` outcome and throws; a failure
 * event is a named follow-up, not part of this hook.
 *
 * [duration] is measured on the engine's injected [Clock] — from the start of
 * the step's first attempt to the journaled completion — so the value is
 * virtual-time-deterministic under a test clock and honest wall time under
 * [Clock.system]; a step that exhausted retries carries every backoff wait in
 * the measurement. [attempt] is the 1-based attempt that completed (`1` for a
 * first-try success).
 */
public data class StepCompletedEvent(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val duration: Duration,
    public val attempt: Int,
)
