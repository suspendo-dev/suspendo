package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import java.time.Duration
import kotlin.time.Duration as RetryDuration

/**
 * Receiver of a [Suspendo.workflow] body — the handle through which workflow
 * code executes durable steps and durable sleeps.
 *
 * One instance exists per workflow *invocation*: a fresh instance is created
 * on every replay, so the per-invocation name registries never leak across
 * runs (see [step] and [delayUntil]).
 *
 * M1 execution model: steps run sequentially inside the workflow body.
 * Concurrent `step` calls within one workflow are a later-milestone concern
 * (design notes, open question 2).
 */
public class WorkflowContext internal constructor(
    public val workflowId: WorkflowId,
    private val journal: Journal,
    public val clock: Clock,
    private val delayFn: suspend (RetryDuration) -> Unit,
) {

    private val declaredStepNames = mutableSetOf<String>()

    private val declaredTimerNames = mutableSetOf<String>()

    /**
     * Executes one durable step (design notes, D2 + D3 + D8).
     *
     * Journal semantics for `([workflowId], [name])`:
     *  1. A *completed* record short-circuits the step — the recorded payload
     *     is returned and [block] is **never run**.
     *  2. No record (or a *failed* record, which is not terminal) → the step
     *     runs up to `[retry].maxAttempts` times: [Journal.markRunning] is
     *     journaled before each attempt, then [block] runs.
     *     - Success → the payload is journaled as `Completed` (superseding any
     *       earlier `Failed` attempt) and returned.
     *     - [block] throws → a `Failed(message, retryable, attempt)` record is
     *       journaled with `retryable = attempt < retry.maxAttempts`. If
     *       attempts remain, the engine waits via its injectable delay functor
     *       for `retry.delayAfter(attempt)` and tries again; once exhausted,
     *       single-attempt steps (`maxAttempts == 1`) rethrow the original
     *       exception unchanged, while multi-attempt steps fail with
     *       [StepRetriesExhaustedException] carrying all attempt causes.
     *     - [CancellationException] propagates immediately **without**
     *       journaling a failure and **without** retrying — a cancelled step is
     *       unfinished, not failed, so a later replay re-executes it (design
     *       notes, open question 2).
     *
     * Retry attempt counting is scoped to one workflow invocation in M1
     * (cross-restart retry budgets belong to recovery, design notes D5).
     *
     * # IDEMPOTENCY — READ BEFORE WRITING STEP BODIES
     *
     * A crash between the block's side effects and the journal write — or a
     * retry after a partial failure — re-executes [block] with no memory of
     * the interrupted attempt. Every step body (especially any step opting
     * into [retry]) must therefore be idempotent, or its external effects must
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
     *
     * A [WorkflowYieldedException] escaping [block] (a durable sleep started
     * inside a step) propagates immediately **without** journaling a failure
     * and **without** retrying — a yielded step is asleep, not failed; the
     * resumed run re-executes it and the sleep continues from the journal
     * record (see [delayUntil]).
     */
    public suspend fun step(
        name: String,
        retry: RetryPolicy = RetryPolicy.none,
        block: suspend () -> String?,
    ): String? {
        if (!declaredStepNames.add(name)) {
            throw DuplicateStepException(workflowId, name)
        }
        val ref = StepRef(workflowId, name)
        val recorded = journal.lookup(ref)
        if (recorded is StepOutcome.Completed) {
            return recorded.payload
        }
        return executeWithRetries(ref, retry, block)
    }

    private suspend fun executeWithRetries(
        ref: StepRef,
        retry: RetryPolicy,
        block: suspend () -> String?,
    ): String? {
        val causes = mutableListOf<Throwable>()
        for (attempt in 1..retry.maxAttempts) {
            journal.markRunning(ref)
            val result = runCatching { block() }
            if (result.isSuccess) {
                val payload = result.getOrNull()
                journal.complete(ref, StepOutcome.Completed(payload))
                return payload
            }
            val failure = result.exceptionOrNull() ?: error("failed step result without exception")
            if (failure is CancellationException || failure is WorkflowYieldedException) {
                // a cancelled step is unfinished, a yielded step is asleep — neither is failed or retried
                throw failure
            }
            val willRetry = attempt < retry.maxAttempts
            journal.fail(ref, StepOutcome.Failed(failure.message, retryable = willRetry, attempt = attempt))
            causes += failure
            if (willRetry) {
                delayFn(retry.delayAfter(attempt))
            }
        }
        throw exhaustedException(ref, causes)
    }

    private fun exhaustedException(ref: StepRef, causes: List<Throwable>): Throwable =
        if (causes.size == 1) {
            causes.single()
        } else {
            StepRetriesExhaustedException(
                workflowId = ref.workflowId,
                stepName = ref.name,
                attempts = causes.size,
                causes = causes.toList(),
            )
        }

    /**
     * Durable sleep (design notes, D4): a journaled timer, not a parked
     * coroutine. Appends a [TimerRecord] due at `clock.now() + duration` and
     * **ends the current run invocation** by throwing
     * [WorkflowYieldedException] — the code after this call does not run
     * until the sleep is over, yet nothing is parked and no coroutine sleeps.
     *
     * The sleep is over when the journal says so. On re-invocation:
     *  - no record yet → one is scheduled, the invocation yields;
     *  - a `SCHEDULED` record whose deadline is still ahead → yields again
     *    (a replay before the timer fired keeps waiting — no re-scheduling);
     *  - a `SCHEDULED` record whose deadline has passed → the timer is
     *    consumed ([Journal.markTimerFired]) and the body **continues past
     *    the sleep**; steps already completed before it are skipped by the
     *    normal journal rules ([step]);
     *  - a `FIRED` record → already consumed on an earlier resume, continues.
     *
     * Waking the run is the timer poller's job ([TimerPoller]): it scans the
     * journal on an interval and re-invokes the workflow when a timer comes
     * due. Firing is **at-least-once** — the poller may re-deliver a timer
     * the resumed run has not consumed yet, and scans may fire late by up to
     * one scan interval; both are harmless because consumption above is
     * idempotent and time-based.
     *
     * Timer names are unique per workflow invocation (same rule as step
     * names): registering [name] twice in one run fails fast with
     * [DuplicateTimerException]. A zero or negative [duration] continues
     * immediately without scheduling anything. The journal backend must
     * implement the timer operations — backends without them fail fast via
     * the `Journal` defaults.
     */
    public suspend fun delayUntil(name: String, duration: Duration) {
        require(!duration.isNegative) { "delayUntil duration must not be negative, was $duration" }
        if (!declaredTimerNames.add(name)) {
            throw DuplicateTimerException(workflowId, name)
        }
        if (duration.isZero) return // nothing to wait for — no journal write
        val ref = TimerRef(workflowId, name)
        val timer = journal.lookupTimer(ref)
            ?: TimerRecord(ref, clock.now().plus(duration), TimerStatus.SCHEDULED)
                .also { journal.scheduleTimer(it) }
        if (timer.status == TimerStatus.FIRED || !clock.now().isBefore(timer.dueAt)) {
            // the deadline has passed (fired by the poller or elapsed between
            // replays): consume the timer and continue past the sleep
            if (timer.status == TimerStatus.SCHEDULED) journal.markTimerFired(ref)
            return
        }
        throw WorkflowYieldedException(workflowId, ref)
    }
}
