package dev.suspendo.core

import kotlin.time.Duration

/**
 * Thrown when a step's block exceeds its [timeout][WorkflowContext.step] and
 * the timeout is the step's final failure: single-attempt steps
 * ([RetryPolicy.none]) throw it directly, multi-attempt steps carry it as the
 * last cause of a [StepRetriesExhaustedException].
 *
 * Deliberately **not** a `CancellationException`: a timeout is a durable,
 * journaled step failure, while a `CancellationException` escaping a workflow
 * means the run itself was cancelled (unfinished, nothing journaled). Wrapping
 * the coroutine-level timeout signal keeps those two meanings apart.
 *
 * The durable-execution hazard still applies: cancelling the block did not
 * un-happen its side effects (see the idempotency contract on
 * [WorkflowContext.step]).
 */
public class StepTimedOutException(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val timeout: Duration,
) : SuspendoException("Step '$stepName' in workflow '$workflowId' timed out after $timeout")
