package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import java.time.Duration as JavaDuration
import kotlin.coroutines.coroutineContext
import kotlin.time.toKotlinDuration
import kotlin.time.Duration as KotlinDuration

/** Internal execution context for [executeSideEffect]. */
internal data class SideEffectCall(
    val ref: StepRef,
    val journal: SideEffectJournal,
    val clock: Clock,
    val idempotencyKey: String,
    val onUnknownOutcome: SideEffectRecoveryPolicy,
    val timeout: KotlinDuration,
    val retry: RetryPolicy,
    val maxKeyAge: KotlinDuration?,
    val isOutcomeKnownFailed: (Throwable) -> Boolean = { false },
    val delayFn: suspend (KotlinDuration) -> Unit,
)

/**
 * Runs the D12 side-effect state machine for [call], with every journaled
 * access admitted through the guarded replay start [guard] (design notes, D20;
 * issue #140) — the write-ahead intent row of a run pruned mid-invocation is
 * `INTENT_RECORDED` and survives a prune by the D20 per-row filter, so an
 * aborted guard leaves it as the evidence awaiting manual resolution (D12)
 * instead of completing over an amputated journal:
 * - fast-path read via [SideEffectJournal.lookupSideEffect] for replays;
 * - atomic first-writer intent registration via [SideEffectJournal.recordIntent];
 * - `COMPLETED` returns recorded payload without running [block];
 * - `FAILED` throws [SideEffectFailedException];
 * - `INTENT_RECORDED` fails closed under [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION]
 *   when already present (`created = false`) or on any non-cancellation failure/timeout, or
 *   re-executes with the canonical persisted key under [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY];
 * - a body failure matching [WorkflowContext.sideEffect]'s `isOutcomeKnownFailed` (issue #290)
 *   commits the `FAILED` verdict via [SideEffectJournal.failSideEffect] and throws
 *   [SideEffectFailedException] instead of escalating to manual resolution.
 */
internal suspend fun executeSideEffect(
    call: SideEffectCall,
    guard: ReplayGuard,
    block: suspend (persistedKey: String) -> String?,
): String? {
    val existing = guard.access { call.journal.lookupSideEffect(call.ref) }
    val registration = if (existing != null) {
        IntentRegistration(existing, created = false)
    } else {
        guard.access { call.journal.recordIntent(call.ref, call.idempotencyKey) }
    }
    val record = registration.record
    return when (record.status) {
        SideEffectStatus.COMPLETED -> record.payload
        SideEffectStatus.FAILED -> throw SideEffectFailedException(
            workflowId = call.ref.workflowId,
            stepName = call.ref.name,
            idempotencyKey = record.idempotencyKey,
            errorMessage = record.errorMessage,
        )
        SideEffectStatus.INTENT_RECORDED -> {
            val persistedKey = record.idempotencyKey
            val mustEscalate = !registration.created && (
                call.onUnknownOutcome == SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION ||
                    isKeyExpired(record, call)
                )
            if (mustEscalate) {
                throw SideEffectOutcomeUnknownException(call.ref.workflowId, call.ref.name, persistedKey)
            }
            dispatchIntent(call, guard, record, block)
        }
    }
}

private fun isKeyExpired(record: SideEffectRecord, call: SideEffectCall): Boolean =
    call.maxKeyAge?.let { limit ->
        val createdAt = record.createdAt
        createdAt == null || JavaDuration.between(createdAt, call.clock.now()).toKotlinDuration() > limit
    } ?: false

// LongParameterList: private retry driver for executeSideEffect — threads the
// replay guard plus the call's journal/clock/retry knobs untouched.
@Suppress("LongParameterList")
private suspend fun dispatchIntent(
    call: SideEffectCall,
    guard: ReplayGuard,
    record: SideEffectRecord,
    block: suspend (persistedKey: String) -> String?,
): String? {
    val persistedKey = record.idempotencyKey
    val causes = mutableListOf<Throwable>()
    for (attempt in 1..call.retry.maxAttempts) {
        if (attempt > 1 && isKeyExpired(record, call)) {
            throw SideEffectOutcomeUnknownException(
                call.ref.workflowId,
                call.ref.name,
                persistedKey,
                cause = causes.lastOrNull(),
            )
        }
        val result = runAttempt(call.timeout) { block(persistedKey) }
        when (result) {
            is AttemptOutcome.Completed -> {
                // Guarded completion (D20): user code ran since the intent was
                // registered — a prune committing under it aborts this write, and
                // the surviving INTENT_RECORDED row stays the D12 evidence.
                guard.access { call.journal.completeSideEffect(call.ref, result.payload) }
                return result.payload
            }
            is AttemptOutcome.Failed -> {
                causes += handleAttemptFailure(call, guard, persistedKey, result.failure, result.kind)
                if (attempt < call.retry.maxAttempts) {
                    call.delayFn(call.retry.delayAfter(attempt))
                }
            }
        }
    }
    throw exhaustedException(call.ref, causes)
}

/**
 * Classifies one failed side-effect attempt: rethrows external cancellation / yield
 * unchanged (D9), or under [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION] either
 * records the known-failed verdict and throws [SideEffectFailedException] when the call's
 * [WorkflowContext.sideEffect] `isOutcomeKnownFailed` predicate matches the body failure
 * (issue #290 — consulted only for [AttemptOutcome.FailureKind.BODY_FAILURE], never an
 * engine timeout, whose remote outcome stays unknown by definition, and never a
 * cancellation, which [classifyFailure] has already rethrown), or wraps any other
 * non-cancellation failure into [SideEffectOutcomeUnknownException]; under
 * [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY] returns the effective failure for retry
 * accounting, predicate out of scope.
 */
// LongParameterList: private classifier threading the call's knobs, the replay guard for
// the known-failed verdict write, plus the attempt's failure kind — one caller, named
// arguments at the call site.
@Suppress("LongParameterList")
private suspend fun handleAttemptFailure(
    call: SideEffectCall,
    guard: ReplayGuard,
    persistedKey: String,
    failure: Throwable,
    kind: AttemptOutcome.FailureKind,
): Throwable {
    val effectiveFailure = classifyFailure(failure, call.ref, call.timeout, kind) ?: throw failure
    if (call.onUnknownOutcome != SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION) {
        return effectiveFailure
    }
    if (kind == AttemptOutcome.FailureKind.BODY_FAILURE && call.isOutcomeKnownFailed(effectiveFailure)) {
        recordKnownFailed(call, guard, persistedKey, effectiveFailure)
    }
    throw SideEffectOutcomeUnknownException(call.ref.workflowId, call.ref.name, persistedKey, cause = effectiveFailure)
}

/**
 * Commits the guarded known-failed verdict (issue #290) and throws
 * [SideEffectFailedException] — never returns. Guarded like every journaled
 * write (D20): the body definitively failed before any recorded outcome, a
 * prune committing under the guard aborts this write, and the surviving
 * `INTENT_RECORDED` row stays the D12 evidence.
 */
// LongParameterList: private verdict writer threading the call, the replay guard, the
// persisted key, and the classified failure — one caller, named arguments at the call site.
@Suppress("LongParameterList")
private suspend fun recordKnownFailed(
    call: SideEffectCall,
    guard: ReplayGuard,
    persistedKey: String,
    failure: Throwable,
): Nothing {
    guard.access { call.journal.failSideEffect(call.ref, failure.message) }
    throw SideEffectFailedException(
        workflowId = call.ref.workflowId,
        stepName = call.ref.name,
        idempotencyKey = persistedKey,
        errorMessage = failure.message,
    )
}

/**
 * The engine's verdict on a failed attempt (design notes, D11): a
 * [StepTimedOutException] when the attempt's own engine timeout fired
 * ([FailureKind.ENGINE_TIMEOUT]); `null` when the failure must propagate
 * unchanged — an external cancellation of the run (host shutdown, admin
 * kill) or a durable-sleep yield; the failure itself for anything thrown by
 * the body — including a [TimeoutCancellationException] an inner user
 * `withTimeout` created ([FailureKind.BODY_TIMEOUT]): a body failure under
 * the step's own retry policy, never the engine's timeout and never the
 * run's cancellation (issue #243 finding 4).
 */
// LongParameterList: the classification verdict needs the failure, the step
// identity (for the timeout exception), the window (for its message), and the
// attempt's failure kind — mirrors the pre-#243 signature's shape.
@Suppress("LongParameterList")
internal fun classifyFailure(
    failure: Throwable,
    ref: StepRef,
    timeout: KotlinDuration,
    kind: AttemptOutcome.FailureKind,
): Throwable? = when (kind) {
    AttemptOutcome.FailureKind.ENGINE_TIMEOUT -> StepTimedOutException(ref.workflowId, ref.name, timeout)
    AttemptOutcome.FailureKind.BODY_TIMEOUT -> failure
    AttemptOutcome.FailureKind.BODY_FAILURE -> when {
        failure is CancellationException || failure is WorkflowYieldedException -> null
        else -> failure
    }
}

/**
 * Runs one attempt of [block] under [timeout] and reports its outcome as an
 * [AttemptOutcome], carrying the block's own failure across `withTimeout`'s
 * coroutine boundary as a value so kotlinx stack-trace recovery never clones
 * it (D8).
 *
 * The timeout's ownership is decided by the arrival path (issue #243
 * finding 4, probe-verified): the engine's timeout fires by cancelling the
 * attempt's own `TimeoutCoroutine`, which then THROWS its
 * [TimeoutCancellationException] across the `withTimeout` boundary — the
 * block's swallowed completion is discarded — while a TCE thrown by an inner
 * user `withTimeout` inside the body arrives block-captured as an ordinary
 * value. So a TCE crossing the boundary (while this coroutine is still
 * active, keeping an externally-cancelled run external) is
 * [FailureKind.ENGINE_TIMEOUT]; a TCE captured from the body is
 * [FailureKind.BODY_TIMEOUT]; every other captured throwable stays
 * [FailureKind.BODY_FAILURE] with the ordinary cancellation rules of D9.
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun runAttempt(timeout: KotlinDuration, block: suspend () -> String?): AttemptOutcome =
    try {
        when (val captured = withTimeout(timeout) {
            try {
                CapturedStepResult.Success(block())
            } catch (original: Throwable) {
                CapturedStepResult.Failure(original)
            }
        }) {
            is CapturedStepResult.Success -> AttemptOutcome.Completed(captured.payload)
            is CapturedStepResult.Failure -> AttemptOutcome.Failed(
                captured.original,
                if (captured.original is TimeoutCancellationException) {
                    AttemptOutcome.FailureKind.BODY_TIMEOUT
                } else {
                    AttemptOutcome.FailureKind.BODY_FAILURE
                },
            )
        }
    } catch (boundary: TimeoutCancellationException) {
        val kind = if (coroutineContext.isActive) {
            AttemptOutcome.FailureKind.ENGINE_TIMEOUT
        } else {
            AttemptOutcome.FailureKind.BODY_FAILURE
        }
        AttemptOutcome.Failed(boundary, kind)
    } catch (boundary: Throwable) {
        AttemptOutcome.Failed(boundary, AttemptOutcome.FailureKind.BODY_FAILURE)
    }

/** One attempt's outcome, with the engine timeout kept apart from body failures (issue #243 finding 4). */
internal sealed interface AttemptOutcome {
    /** Whose failure a failed attempt carries — decided by the exception's arrival path. */
    enum class FailureKind {
        /** The attempt's own `withTimeout` fired — becomes a [StepTimedOutException]. */
        ENGINE_TIMEOUT,

        /** A `TimeoutCancellationException` an inner user `withTimeout` threw inside the body — an ordinary body failure. */
        BODY_TIMEOUT,

        /** Any other body throwable, under the ordinary D9 cancellation rules. */
        BODY_FAILURE,
    }

    /** The body completed with [payload] (possibly null). */
    data class Completed(val payload: String?) : AttemptOutcome

    /** The attempt failed: [failure] with the [kind] decide the classification. */
    data class Failed(val failure: Throwable, val kind: FailureKind) : AttemptOutcome
}

internal fun exhaustedException(ref: StepRef, causes: List<Throwable>): Throwable =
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

private sealed interface CapturedStepResult {
    data class Success(val payload: String?) : CapturedStepResult
    data class Failure(val original: Throwable) : CapturedStepResult
}
