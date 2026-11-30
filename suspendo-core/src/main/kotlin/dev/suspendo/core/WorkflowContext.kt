package dev.suspendo.core

import kotlinx.coroutines.CancellationException

/**
 * Receiver of a [Suspendo.workflow] body — the handle through which workflow
 * code executes durable steps.
 *
 * One instance exists per workflow *invocation*: a fresh instance is created
 * on every replay, so the per-invocation step-name registry never leaks
 * across runs (see [step]).
 *
 * M1 execution model: steps run sequentially inside the workflow body.
 * Concurrent `step` calls within one workflow are a later-milestone concern
 * (design notes, open question 2).
 */
public class WorkflowContext internal constructor(
    public val workflowId: WorkflowId,
    private val journal: Journal,
) {

    private val declaredStepNames = mutableSetOf<String>()

    /**
     * Executes one durable step (design notes, D2 + D3).
     *
     * Journal semantics for `([workflowId], [name])`:
     *  1. A *completed* record short-circuits the step — the recorded payload
     *     is returned and [block] is **never run**.
     *  2. No record (or a *failed* record, which is not terminal) → the step
     *     runs: [Journal.markRunning] is journaled first, then [block] runs.
     *     - Success → the payload is journaled as `Completed` and returned.
     *     - [block] throws → a `Failed` record is journaled and the original
     *       exception propagates unchanged. A failed record is not terminal:
     *       the next replay re-executes the block (an automatic retry policy
     *       is a separate M1 issue).
     *     - [CancellationException] propagates **without** journaling a
     *       failure — a cancelled step is unfinished, not failed, so a later
     *       replay re-executes it (full cancellation semantics: design notes,
     *       open question 2).
     *
     * # IDEMPOTENCY — READ BEFORE WRITING STEP BODIES
     *
     * A crash between the block's side effects and the journal write is
     * indistinguishable from a step that was still *running*: on replay the
     * block **re-executes with no memory of the interrupted attempt**. Every
     * step body must therefore be idempotent — or its external effects must
     * be deduplicated with an idempotency key of `workflowId + step name`.
     * This is the workflow author's responsibility — the same contract
     * DBOS/Restate give their users; the engine cannot make arbitrary code
     * idempotent.
     *
     * Step names are unique per workflow invocation: registering [name] twice
     * in one run fails fast with [DuplicateStepException] (the journal is
     * keyed by workflow id + step name, so a duplicate would make records
     * ambiguous). Replays are exempt — each invocation tracks its own names.
     *
     * Payloads are `String?` for M1; a payload codec (issue #2) can slot in
     * as an overload without changing this signature — the engine's payload
     * currency is the journal's `String?` end to end.
     */
    public suspend fun step(name: String, block: suspend () -> String?): String? {
        if (!declaredStepNames.add(name)) {
            throw DuplicateStepException(workflowId, name)
        }
        val ref = StepRef(workflowId, name)
        val recorded = journal.lookup(ref)
        if (recorded is StepOutcome.Completed) {
            return recorded.payload
        }
        journal.markRunning(ref)
        val result = runCatching { block() }
        return result.fold(
            onSuccess = { payload ->
                journal.complete(ref, StepOutcome.Completed(payload))
                payload
            },
            onFailure = { throwable ->
                if (throwable !is CancellationException) {
                    // a cancelled step is unfinished, not failed — no Failed record
                    journal.fail(ref, StepOutcome.Failed(throwable.message, retryable = false))
                }
                throw throwable
            },
        )
    }
}
