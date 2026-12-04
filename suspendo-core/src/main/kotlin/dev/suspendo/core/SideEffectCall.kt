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
 *   re-executes with the canonical persisted key under [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY].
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
        if (result.isSuccess) {
            val payload = result.getOrNull()
            // Guarded completion (D20): user code ran since the intent was
            // registered — a prune committing under it aborts this write, and
            // the surviving INTENT_RECORDED row stays the D12 evidence.
            guard.access { call.journal.completeSideEffect(call.ref, payload) }
            return payload
        }
        val failure = result.exceptionOrNull() ?: error("failed side effect result without exception")
        causes += handleAttemptFailure(call, persistedKey, failure)
        if (attempt < call.retry.maxAttempts) {
            call.delayFn(call.retry.delayAfter(attempt))
        }
    }
    throw exhaustedException(call.ref, causes)
}

/**
 * Classifies one failed side-effect attempt: rethrows external cancellation / yield
 * unchanged (D9), wraps any non-cancellation failure into [SideEffectOutcomeUnknownException]
 * under [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION], or returns the effective
 * failure for retry accounting under [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY].
 */
private suspend fun handleAttemptFailure(
    call: SideEffectCall,
    persistedKey: String,
    failure: Throwable,
): Throwable {
    val effectiveFailure = classifyFailure(failure, call.ref, call.timeout) ?: throw failure
    if (call.onUnknownOutcome == SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION) {
        throw SideEffectOutcomeUnknownException(call.ref.workflowId, call.ref.name, persistedKey, cause = effectiveFailure)
    }
    return effectiveFailure
}

/**
 * The engine's verdict on a failed attempt (design notes, D11): a
 * [StepTimedOutException] when the engine's own timeout fired; `null` when
 * the failure must propagate unchanged — an external cancellation of the
 * run (host shutdown, admin kill) or a durable-sleep yield; the failure
 * itself for anything thrown by the body.
 */
internal suspend fun classifyFailure(failure: Throwable, ref: StepRef, timeout: KotlinDuration): Throwable? {
    if (failure is TimeoutCancellationException && coroutineContext.isActive) {
        return StepTimedOutException(ref.workflowId, ref.name, timeout)
    }
    if (failure is CancellationException || failure is WorkflowYieldedException) return null
    return failure
}

/**
 * Runs one attempt of [block] under [timeout] and reports its outcome as a
 * [Result], carrying the block's own failure across `withTimeout`'s coroutine
 * boundary as a value so kotlinx stack-trace recovery never clones it (D8).
 */
@Suppress("TooGenericExceptionCaught")
internal suspend fun runAttempt(timeout: KotlinDuration, block: suspend () -> String?): Result<String?> =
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
