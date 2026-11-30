package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.time.Duration
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration as KotlinDuration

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
 * (deferred to a later milestone — see the design notes, "Deferred (deliberately)").
 */
public class WorkflowContext internal constructor(
    public val workflowId: WorkflowId,
    private val journal: Journal,
    public val clock: Clock,
    private val delayFn: suspend (KotlinDuration) -> Unit,
) {

    private val declaredStepNames = mutableSetOf<String>()

    private val declaredTimerNames = mutableSetOf<String>()

    /**
     * Executes one durable step (design notes, D2 + D3 + D8 + D11).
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
     *     - [block] exceeds [timeout] → the block coroutine is cancelled
     *       (`kotlinx.coroutines.withTimeout`, measured **per attempt** — each
     *       retry gets a fresh window) and the timeout is journaled as a
     *       `Failed(timeout message, retryable, attempt)` and treated exactly
     *       like a thrown failure: it shares the retry budget and attempt
     *       counter with thrown failures, and as the final failure it surfaces
     *       as [StepTimedOutException] (single-attempt) or as the last cause of
     *       [StepRetriesExhaustedException] (multi-attempt). The default
     *       [KotlinDuration.INFINITE] disables the timeout entirely — steps
     *       that do not opt in keep the exact pre-timeout semantics.
     *     - [CancellationException] propagates immediately **without**
     *       journaling a failure and **without** retrying — a cancelled step is
     *       unfinished, not failed, so a later replay re-executes it (design
     *       notes, D9). This covers **external** cancellation
     *       only; the engine's own timeout cancellation is converted to a step
     *       failure (above). An outer `withTimeout` cancelling the whole
     *       workflow counts as external: it reaches the engine as a
     *       [TimeoutCancellationException], but only after this coroutine is
     *       already cancelled, which is how the two are told apart.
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
     * ## Timeout does not un-happen anything
     *
     * A [timeout] fires by **cancelling** the block coroutine — and
     * cancellation is cooperative: the block stops at its next suspension
     * point, but a side effect it already performed (an HTTP call sent, a row
     * written, an email dispatched) **has happened**. The journaled timeout
     * failure and any retry then run the body again on top of those effects.
     * A step that sets [timeout] — even more than one that only opts into
     * [retry] — must be idempotent under partial execution, or its effects
     * must carry an idempotency key of `workflowId + step name`.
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
    // LongParameterList: timeout and retry are independent opt-in knobs of a
    // durable step (D8 + D11); every caller uses named arguments, so the
    // defaults keep the plain `step(name) { ... }` shape. Same rationale as
    // Suspendo.workflow's suppress.
    @Suppress("LongParameterList")
    public suspend fun step(
        name: String,
        timeout: KotlinDuration = KotlinDuration.INFINITE,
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
        return executeWithRetries(ref, timeout, retry, block)
    }

    // LongParameterList: private mirror of the `step` signature — timeout and
    // retry are the same independent opt-in knobs, threaded through untouched.
    @Suppress("LongParameterList")
    private suspend fun executeWithRetries(
        ref: StepRef,
        timeout: KotlinDuration,
        retry: RetryPolicy,
        block: suspend () -> String?,
    ): String? {
        val causes = mutableListOf<Throwable>()
        for (attempt in 1..retry.maxAttempts) {
            journal.markRunning(ref)
            val result = runAttempt(timeout, block)
            if (result.isSuccess) {
                val payload = result.getOrNull()
                journal.complete(ref, StepOutcome.Completed(payload))
                return payload
            }
            val failure = result.exceptionOrNull() ?: error("failed step result without exception")
            val effectiveFailure = classifyFailure(failure, ref, timeout)
            if (effectiveFailure == null) {
                // a cancelled step is unfinished, a yielded step is asleep — neither is failed or retried
                throw failure
            }
            val willRetry = attempt < retry.maxAttempts
            journal.fail(ref, StepOutcome.Failed(effectiveFailure.message, retryable = willRetry, attempt = attempt))
            causes += effectiveFailure
            if (willRetry) {
                delayFn(retry.delayAfter(attempt))
            }
        }
        throw exhaustedException(ref, causes)
    }

    /**
     * The engine's verdict on a failed attempt (design notes, D11): a
     * [StepTimedOutException] when the engine's own timeout fired; `null` when
     * the failure must propagate unchanged — an external cancellation of the
     * run (host shutdown, admin kill) or a durable-sleep yield; the failure
     * itself for anything thrown by the body. An outer `withTimeout` around
     * the whole workflow also cancels this coroutine, so "a timeout that fired
     * while the coroutine is still active" is exactly what separates our
     * timeout from an external cancellation.
     */
    private suspend fun classifyFailure(failure: Throwable, ref: StepRef, timeout: KotlinDuration): Throwable? {
        if (failure is TimeoutCancellationException && coroutineContext.isActive) {
            return StepTimedOutException(ref.workflowId, ref.name, timeout)
        }
        if (failure is CancellationException || failure is WorkflowYieldedException) return null
        return failure
    }

    /**
     * Runs one attempt of [block] under [timeout] and reports its outcome as a
     * [Result]. The block's failure is carried across `withTimeout`'s coroutine
     * boundary as a **value** ([CapturedStepResult]), not rethrown from inside
     * it — kotlinx stack-trace recovery clones every exception that crosses a
     * coroutine boundary, and step failures must keep their original identity
     * (D8: single-attempt steps rethrow "the original exception unchanged").
     * The boundary's own failures — this timeout firing or an outer
     * `withTimeout` cancelling the run — are caught as throwables exactly as
     * thrown ([TimeoutCancellationException] is never cloned by recovery).
     */
    // TooGenericExceptionCaught: a step attempt must capture *any* failure the
    // body throws and carry it across the withTimeout boundary as a value —
    // rethrowing it there is exactly what recovery would clone.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun runAttempt(timeout: KotlinDuration, block: suspend () -> String?): Result<String?> =
        try {
            when (val captured = withTimeout(timeout) {
                try {
                    CapturedStepResult.Success(block())
                } catch (original: Throwable) {
                    CapturedStepResult.Failure(original)
                }
            }) {
                is CapturedStepResult.Success -> Result.success(captured.payload)
                is CapturedStepResult.Failure -> Result.failure(captured.original)
            }
        } catch (boundary: Throwable) {
            Result.failure(boundary)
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

/**
 * A step attempt's outcome carried as a value across `withTimeout`'s coroutine
 * boundary ([WorkflowContext.runAttempt]) so the block's own exception never
 * crosses the boundary as a thrown exception — kotlinx stack-trace recovery
 * would clone it and break the "original exception unchanged" contract (D8).
 * Internal control-flow detail of the step engine, not part of the API.
 */
private sealed interface CapturedStepResult {
    /** The block returned a payload — the attempt completed inside its window. */
    data class Success(val payload: String?) : CapturedStepResult

    /** The block threw — [original] is rethrown outside the boundary untouched. */
    data class Failure(val original: Throwable) : CapturedStepResult
}
