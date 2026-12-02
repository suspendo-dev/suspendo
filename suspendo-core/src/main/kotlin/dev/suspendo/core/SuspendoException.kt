package dev.suspendo.core

/**
 * Base exception for Suspendo library failures.
 *
 * Catching [SuspendoException] lets workflow callers handle library-level
 * errors ([DuplicateStepException], [DuplicateTimerException],
 * [DuplicateSignalWaitException], [StepRetriesExhaustedException],
 * [StepTimedOutException], [SideEffectOutcomeUnknownException],
 * [SideEffectFailedException], [PayloadDecodeException]) with a single handler
 * without intercepting user-domain exceptions thrown by step bodies.
 *
 * [WorkflowYieldedException] intentionally does **not** extend
 * [SuspendoException]: it is an internal control-flow signal raised by
 * [WorkflowContext.delayUntil] or [WorkflowContext.awaitSignal] /
 * [WorkflowContext.awaitSignalOrNull] when a durable wait is pending, not a
 * failure, so a `catch (e: SuspendoException)` block never swallows a healthy
 * durable sleep or signal wait.
 */
public open class SuspendoException(
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)
