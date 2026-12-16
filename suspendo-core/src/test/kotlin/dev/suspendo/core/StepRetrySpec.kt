package dev.suspendo.core

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CancellationException
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.toJavaDuration
import java.time.Duration as JavaDuration

/** Captures every journal mutation in order so retry specs verify per-attempt accounting. */
private class RecordingJournal(private val delegate: Journal = InMemoryJournal()) : Journal by delegate {
    val events = mutableListOf<String>()
    val failures = mutableListOf<StepOutcome.Failed>()

    override suspend fun markRunning(ref: StepRef) {
        events += "running:${ref.name}"
        delegate.markRunning(ref)
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        events += "completed:${ref.name}:${outcome.payload}"
        delegate.complete(ref, outcome)
    }

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        events += "failed:${ref.name}:${outcome.attempt}:${outcome.retryable}"
        failures += outcome
        delegate.fail(ref, outcome)
    }
}

/** Wires [Suspendo.workflow] to a [RecordingJournal] and [VirtualClock] so delays never sleep for real. */
private class RetryHarness {
    val journal = RecordingJournal()
    val clock = VirtualClock(Instant.ofEpochSecond(0))
    val delays = mutableListOf<Duration>()

    suspend fun <T> workflow(id: String, block: suspend WorkflowContext.() -> T): T =
        Suspendo.workflow(
            workflowId = WorkflowId(id),
            journal = journal,
            clock = clock,
            delay = { d ->
                delays += d
                clock.advanceBy(d.toJavaDuration())
            },
            block = block,
        )
}

class StepRetrySpec : FunSpec({

    test("policy factories compute expected backoff sequences and reject invalid parameters") {
        RetryPolicy.none shouldBe Backoff.none
        RetryPolicy.none.maxAttempts shouldBe 1
        RetryPolicy.none.delayAfter(1) shouldBe Duration.ZERO

        val defaultFixed = Backoff.fixed(50.milliseconds)
        defaultFixed.maxAttempts shouldBe RetryPolicy.DEFAULT_MAX_ATTEMPTS
        (1..2).map { defaultFixed.delayAfter(it) } shouldBe listOf(50.milliseconds, 50.milliseconds)

        val exp = Backoff.exponential(maxAttempts = 4, base = 100.milliseconds, factor = 2.0)
        (1..3).map { exp.delayAfter(it) } shouldBe listOf(100.milliseconds, 200.milliseconds, 400.milliseconds)
        Backoff.exponential().delayAfter(1) shouldBe RetryPolicy.DEFAULT_BASE_DELAY
        Backoff.exponential(base = Duration.ZERO).delayAfter(3) shouldBe Duration.ZERO

        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.fixed(10.milliseconds, maxAttempts = 0) }
        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.fixed((-1).milliseconds) }
        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.exponential(maxAttempts = 0) }
        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.exponential(base = (-1).milliseconds) }
        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.exponential(factor = 0.5) }
        shouldThrowExactly<IllegalArgumentException> { RetryPolicy.exponential(factor = Double.NaN) }
        shouldThrowExactly<IllegalArgumentException> { defaultFixed.delayAfter(0) }
        shouldThrowExactly<IllegalArgumentException> { exp.delayAfter(0) }
        shouldThrowExactly<IllegalArgumentException> { StepOutcome.Failed("err", retryable = false, attempt = 0) }
    }

    test("fixed retry succeeds after transient failures, journals each attempt, and advances virtual clock") {
        val h = RetryHarness()
        var calls = 0

        val result = h.workflow("wf-fixed") {
            step("charge", retry = RetryPolicy.fixed(250.milliseconds, maxAttempts = 4)) {
                calls += 1
                if (calls < 3) error("transient-$calls")
                "charged"
            }
        }

        result shouldBe "charged"
        calls shouldBe 3
        h.delays shouldBe listOf(250.milliseconds, 250.milliseconds)
        h.clock.now() shouldBe Instant.ofEpochMilli(500)
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed("transient-1", retryable = true, attempt = 1),
            StepOutcome.Failed("transient-2", retryable = true, attempt = 2),
        )
        h.journal.events shouldBe listOf(
            "running:charge",
            "failed:charge:1:true",
            "running:charge",
            "failed:charge:2:true",
            "running:charge",
            "completed:charge:charged",
        )
        h.journal.lookup(StepRef(WorkflowId("wf-fixed"), "charge")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "charged"
    }

    test("exponential backoff follows base * factor^(attempt-1) and handles null completion") {
        val h = RetryHarness()
        var calls = 0

        val result = h.workflow("wf-exp") {
            step("notify", retry = Backoff.exponential(maxAttempts = 4, base = 100.milliseconds, factor = 2.0)) {
                calls += 1
                if (calls < 4) error("down-$calls")
                null
            }
        }

        result shouldBe null
        calls shouldBe 4
        h.delays shouldBe listOf(100.milliseconds, 200.milliseconds, 400.milliseconds)
        h.clock.now() shouldBe Instant.ofEpochMilli(700)
        h.journal.lookup(StepRef(WorkflowId("wf-exp"), "notify")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe null
    }

    test("exhausted retries journal final non-retryable failure and fail with aggregated cause") {
        val h = RetryHarness()
        val causes = listOf(IllegalStateException("fail-1"), IllegalStateException("fail-2"), IllegalStateException())
        var calls = 0

        val thrown = shouldThrowExactly<StepRetriesExhaustedException> {
            h.workflow("wf-exhausted") {
                step("charge", retry = Backoff.exponential(maxAttempts = 3, base = 50.milliseconds, factor = 3.0)) {
                    throw causes[calls++]
                }
            }
        }

        calls shouldBe 3
        h.delays shouldBe listOf(50.milliseconds, 150.milliseconds) // no delay after final attempt
        h.clock.now() shouldBe Instant.ofEpochMilli(200)
        thrown.workflowId shouldBe WorkflowId("wf-exhausted")
        thrown.stepName shouldBe "charge"
        thrown.attempts shouldBe 3
        thrown.causes shouldBe causes
        thrown.cause.shouldBeSameInstanceAs(causes[2])
        thrown.suppressedExceptions.toList() shouldBe causes.take(2)
        thrown.message shouldContain "failed after 3 attempts"
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed("fail-1", retryable = true, attempt = 1),
            StepOutcome.Failed("fail-2", retryable = true, attempt = 2),
            StepOutcome.Failed(null, retryable = false, attempt = 3),
        )
        h.journal.lookup(StepRef(WorkflowId("wf-exhausted"), "charge")) shouldBe
            StepOutcome.Failed(null, retryable = false, attempt = 3)
    }

    test("RetryPolicy.none propagates the original exception unchanged without delaying") {
        val h = RetryHarness()
        val boom = IllegalStateException("no-retry")

        val thrown = shouldThrowExactly<IllegalStateException> {
            h.workflow("wf-none") {
                step("charge", retry = RetryPolicy.none) { throw boom }
            }
        }

        thrown.shouldBeSameInstanceAs(boom)
        h.delays.shouldBeEmpty()
        h.journal.failures shouldBe listOf(StepOutcome.Failed("no-retry", retryable = false, attempt = 1))
    }

    test("a completed step short-circuits without running or delaying even when retry is set") {
        val h = RetryHarness()
        h.journal.complete(StepRef(WorkflowId("wf-done"), "charge"), StepOutcome.Completed("cached"))
        var calls = 0

        val result = h.workflow("wf-done") {
            step("charge", retry = Backoff.exponential(maxAttempts = 3)) {
                calls += 1
                "fresh"
            }
        }

        result shouldBe "cached"
        calls shouldBe 0
        h.delays.shouldBeEmpty()
    }

    test("cancellation during a retry attempt or backoff propagates without journaling Failed or retrying") {
        val h = RetryHarness()
        val cancelled = CancellationException("cancelled on attempt 2")
        var calls = 0

        val thrown = shouldThrowExactly<CancellationException> {
            h.workflow("wf-cancel") {
                step("charge", retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                    calls += 1
                    if (calls == 1) error("transient")
                    throw cancelled
                }
            }
        }

        thrown.shouldBeSameInstanceAs(cancelled)
        calls shouldBe 2
        h.delays shouldBe listOf(10.milliseconds)
        h.journal.failures shouldBe listOf(StepOutcome.Failed("transient", retryable = true, attempt = 1))

        val delayJournal = RecordingJournal()
        val cancelDelay = CancellationException("cancelled during backoff")
        var delayCalls = 0
        val thrownInDelay = shouldThrowExactly<CancellationException> {
            Suspendo.workflow(WorkflowId("wf-cancel-delay"), delayJournal, delay = { throw cancelDelay }) {
                step("charge", retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                    delayCalls += 1
                    error("transient")
                }
            }
        }
        thrownInDelay.shouldBeSameInstanceAs(cancelDelay)
        delayCalls shouldBe 1
    }

    test("durable sleep yield inside a retried step propagates without journaling Failed or retrying") {
        val h = RetryHarness()
        var calls = 0

        shouldThrowExactly<WorkflowYieldedException> {
            h.workflow("wf-yield") {
                step("wait-and-charge", retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                    calls += 1
                    delayUntil("nap", JavaDuration.ofMinutes(5))
                    "done"
                }
            }
        }

        calls shouldBe 1
        h.delays.shouldBeEmpty()
        h.journal.failures.shouldBeEmpty()
    }

    test("Suspendo.workflow default delay functor works with zero-duration retries") {
        val journal = InMemoryJournal()
        var calls = 0

        val result = Suspendo.workflow(WorkflowId("wf-default-delay"), journal) {
            step("charge", retry = RetryPolicy.fixed(Duration.ZERO, maxAttempts = 2)) {
                calls += 1
                if (calls == 1) error("once")
                "ok"
            }
        }

        result shouldBe "ok"
        calls shouldBe 2
    }
})
