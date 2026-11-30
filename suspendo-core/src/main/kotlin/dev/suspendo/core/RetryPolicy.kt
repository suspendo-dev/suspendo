package dev.suspendo.core

import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * Per-step retry policy controlling how many attempts a failing step makes and
 * how long the engine waits between consecutive attempts (design notes, D8).
 *
 * Construct via the factories on [RetryPolicy] or the [Backoff] entry point
 * (`Backoff.exponential(...)`).
 */
public sealed interface RetryPolicy {

    /** Total number of attempts (initial execution plus retries). Always `>= 1`. */
    public val maxAttempts: Int

    /**
     * Delay to wait after a failed 1-based [failedAttempt] before launching
     * the next attempt (`1` is the delay between attempt 1 and attempt 2).
     */
    public fun delayAfter(failedAttempt: Int): Duration

    /** No retries: the step runs once and any failure propagates unchanged. */
    public data object None : RetryPolicy {
        override val maxAttempts: Int = 1
        override fun delayAfter(failedAttempt: Int): Duration = Duration.ZERO
    }

    /** Retries up to [maxAttempts] total attempts with a constant [delay] between attempts. */
    public data class Fixed(
        override val maxAttempts: Int,
        public val delay: Duration,
    ) : RetryPolicy {
        init {
            require(maxAttempts >= 1) { "maxAttempts must be at least 1, got $maxAttempts" }
            require(!delay.isNegative()) { "delay must not be negative, got $delay" }
        }

        override fun delayAfter(failedAttempt: Int): Duration {
            require(failedAttempt >= 1) { "failedAttempt must be at least 1, got $failedAttempt" }
            return delay
        }
    }

    /**
     * Retries up to [maxAttempts] total attempts with exponential backoff:
     * `base * factor^(failedAttempt - 1)`.
     */
    public data class Exponential(
        override val maxAttempts: Int,
        public val base: Duration,
        public val factor: Double,
    ) : RetryPolicy {
        init {
            require(maxAttempts >= 1) { "maxAttempts must be at least 1, got $maxAttempts" }
            require(!base.isNegative()) { "base delay must not be negative, got $base" }
            require(factor.isFinite() && factor >= 1.0) { "factor must be finite and >= 1.0, got $factor" }
        }

        override fun delayAfter(failedAttempt: Int): Duration {
            require(failedAttempt >= 1) { "failedAttempt must be at least 1, got $failedAttempt" }
            return if (base == Duration.ZERO) Duration.ZERO else base * factor.pow(failedAttempt - 1)
        }
    }

    public companion object {
        /** Default total attempts for [fixed] and [exponential] policies. */
        public const val DEFAULT_MAX_ATTEMPTS: Int = 3

        /** Default initial backoff delay for [exponential]. */
        public val DEFAULT_BASE_DELAY: Duration = 100.milliseconds

        /** Default multiplicative growth factor for [exponential]. */
        public const val DEFAULT_FACTOR: Double = 2.0

        /** No retries (1 attempt total). */
        public val none: RetryPolicy = None

        /** Retries with a constant [delay] between attempts. */
        public fun fixed(
            delay: Duration,
            maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
        ): RetryPolicy = Fixed(maxAttempts = maxAttempts, delay = delay)

        /** Retries with exponential backoff: `base * factor^(failedAttempt - 1)`. */
        public fun exponential(
            maxAttempts: Int = DEFAULT_MAX_ATTEMPTS,
            base: Duration = DEFAULT_BASE_DELAY,
            factor: Double = DEFAULT_FACTOR,
        ): RetryPolicy = Exponential(maxAttempts = maxAttempts, base = base, factor = factor)
    }
}

/**
 * Ergonomic factory entry point for [RetryPolicy] matching the README surface
 * (`step("charge", retry = Backoff.exponential())`).
 */
public object Backoff {
    /** No retries (1 attempt total). */
    public val none: RetryPolicy = RetryPolicy.none

    /** Retries with a constant [delay] between attempts. */
    public fun fixed(
        delay: Duration,
        maxAttempts: Int = RetryPolicy.DEFAULT_MAX_ATTEMPTS,
    ): RetryPolicy = RetryPolicy.fixed(delay = delay, maxAttempts = maxAttempts)

    /** Retries with exponential backoff: `base * factor^(failedAttempt - 1)`. */
    public fun exponential(
        maxAttempts: Int = RetryPolicy.DEFAULT_MAX_ATTEMPTS,
        base: Duration = RetryPolicy.DEFAULT_BASE_DELAY,
        factor: Double = RetryPolicy.DEFAULT_FACTOR,
    ): RetryPolicy = RetryPolicy.exponential(maxAttempts = maxAttempts, base = base, factor = factor)
}

/**
 * Thrown when a step with retries enabled (`maxAttempts > 1`) fails on every
 * permitted attempt.
 *
 * [cause] is the failure from the final attempt, [causes] holds every attempt's
 * failure in attempt order, and earlier causes are attached as suppressed
 * exceptions so stack traces carry the full history. Steps running with
 * [RetryPolicy.none] (`maxAttempts == 1`) propagate their single failure
 * unchanged instead of wrapping it here.
 */
public class StepRetriesExhaustedException(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val attempts: Int,
    public val causes: List<Throwable>,
) : SuspendoException(
    "Step '$stepName' in workflow '$workflowId' failed after $attempts attempts: " +
        (causes.last().message ?: causes.last()::class.simpleName),
    causes.last(),
) {
    init {
        require(attempts >= 1) { "attempts must be at least 1, got $attempts" }
        require(causes.isNotEmpty()) { "causes must not be empty" }
        causes.dropLast(1).forEach { prior -> addSuppressed(prior) }
    }
}
