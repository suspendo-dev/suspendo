package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** Captures journaled failures so timeout specs verify per-attempt accounting. */
private class TimeoutRecordingJournal(private val delegate: Journal = InMemoryJournal()) : Journal by delegate {
    val failures = mutableListOf<StepOutcome.Failed>()

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        failures += outcome
        delegate.fail(ref, outcome)
    }
}

/**
 * Wires [Suspendo.workflow] to a [TimeoutRecordingJournal] and [VirtualClock]
 * so retry delays never sleep for real; specs run under `runTest` so the
 * timeout's coroutine delay is virtual too.
 */
private class TimeoutHarness {
    val journal = TimeoutRecordingJournal()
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

/** The timeout message the engine journals and throws with. */
private fun timedOut(workflow: String, step: String, timeout: Duration) =
    "Step '$step' in workflow '$workflow' timed out after $timeout"

/**
 * Per-step execution timeout (design notes, D9): an attempt exceeding `timeout`
 * is cancelled and journaled as a retryable failure sharing the retry budget,
 * while an external cancellation propagates without journaling. All time is
 * virtual — no test sleeps.
 */
class StepTimeoutSpec : FunSpec({

    test("a block exceeding its timeout is cancelled, journaled retryable, and retried to success") {
        val h = TimeoutHarness()
        var calls = 0
        var result: String? = null

        runTest {
            result = h.workflow("wf-timeout") {
                step("charge", timeout = 500.milliseconds, retry = RetryPolicy.fixed(100.milliseconds, maxAttempts = 3)) {
                    calls += 1
                    if (calls == 1) delay(10.seconds) // virtual — the attempt blows past the timeout
                    "charged"
                }
            }
        }

        result shouldBe "charged"
        calls shouldBe 2
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed(timedOut("wf-timeout", "charge", 500.milliseconds), retryable = true, attempt = 1),
        )
        h.delays shouldBe listOf(100.milliseconds) // the policy's delay after the timed-out attempt
        h.clock.now() shouldBe Instant.ofEpochMilli(100)
    }

    test("a block finishing just under the timeout completes without a timeout") {
        val h = TimeoutHarness()
        var result: String? = null

        runTest {
            result = h.workflow("wf-under") {
                step("charge", timeout = 1.seconds, retry = RetryPolicy.fixed(50.milliseconds, maxAttempts = 3)) {
                    delay(999.milliseconds) // virtual — inside the window
                    "made it"
                }
            }
        }

        result shouldBe "made it"
        h.journal.failures shouldBe emptyList()
        h.delays shouldBe emptyList()
    }

    test("exhausted retries on timeouts fail with StepRetriesExhaustedException over timed-out attempts") {
        val h = TimeoutHarness()
        var calls = 0

        val thrown = shouldThrowExactly<StepRetriesExhaustedException> {
            runTest {
                h.workflow("wf-exhausted") {
                    step("charge", timeout = 100.milliseconds, retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                        calls += 1
                        delay(1.seconds) // virtual — every attempt times out
                        "never"
                    }
                }
            }
        }

        calls shouldBe 3
        thrown.stepName shouldBe "charge"
        thrown.attempts shouldBe 3
        thrown.causes.size shouldBe 3
        thrown.causes.forEach { it.shouldBeInstanceOf<StepTimedOutException>() }
        val lastCause = thrown.causes.last() as StepTimedOutException
        lastCause.timeout shouldBe 100.milliseconds
        lastCause.message shouldBe timedOut("wf-exhausted", "charge", 100.milliseconds)
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed(timedOut("wf-exhausted", "charge", 100.milliseconds), retryable = true, attempt = 1),
            StepOutcome.Failed(timedOut("wf-exhausted", "charge", 100.milliseconds), retryable = true, attempt = 2),
            StepOutcome.Failed(timedOut("wf-exhausted", "charge", 100.milliseconds), retryable = false, attempt = 3),
        )
    }

    test("a single-attempt timeout throws StepTimedOutException, not a CancellationException") {
        val h = TimeoutHarness()

        val thrown = shouldThrowExactly<StepTimedOutException> {
            runTest {
                h.workflow("wf-single") {
                    step("charge", timeout = 100.milliseconds) {
                        delay(1.seconds) // virtual
                        "never"
                    }
                }
            }
        }

        thrown.workflowId shouldBe WorkflowId("wf-single")
        thrown.stepName shouldBe "charge"
        thrown.timeout shouldBe 100.milliseconds
        thrown.message shouldBe timedOut("wf-single", "charge", 100.milliseconds)
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed(timedOut("wf-single", "charge", 100.milliseconds), retryable = false, attempt = 1),
        )
    }

    test("timeout failures and thrown failures share the retry budget and attempt counter") {
        val h = TimeoutHarness()
        var calls = 0
        var result: String? = null

        runTest {
            result = h.workflow("wf-mixed") {
                step("charge", timeout = 100.milliseconds, retry = RetryPolicy.fixed(20.milliseconds, maxAttempts = 3)) {
                    calls += 1
                    if (calls == 1) error("boom")
                    if (calls == 2) delay(1.seconds) // virtual — attempt 2 times out
                    "ok"
                }
            }
        }

        result shouldBe "ok"
        calls shouldBe 3
        h.journal.failures shouldBe listOf(
            StepOutcome.Failed("boom", retryable = true, attempt = 1),
            StepOutcome.Failed(timedOut("wf-mixed", "charge", 100.milliseconds), retryable = true, attempt = 2),
        )
        h.delays shouldBe listOf(20.milliseconds, 20.milliseconds)
    }

    test("external cancellation inside a step propagates as CancellationException without journaling") {
        val h = TimeoutHarness()
        val caught = CompletableDeferred<Throwable>()
        var entered = false

        runTest {
            val job = launch {
                try {
                    h.workflow("wf-cancel") {
                        step("charge", timeout = 1.days, retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                            entered = true
                            awaitCancellation() // the host cancels the run mid-attempt
                        }
                    }
                } catch (t: Throwable) {
                    caught.complete(t)
                }
            }
            runCurrent() // let the workflow reach the step
            entered shouldBe true

            job.cancel() // host shutdown, admin kill — an external cancellation
            runCurrent() // let cancellation propagate through the engine

            val failure = caught.await()
            failure.shouldBeInstanceOf<CancellationException>()
            h.journal.failures shouldBe emptyList() // unfinished, not failed
            h.journal.lookup(StepRef(WorkflowId("wf-cancel"), "charge")) shouldBe null
        }
    }

    test("an outer withTimeout cancelling the whole workflow is not converted into a step timeout") {
        val h = TimeoutHarness()

        val thrown = shouldThrowExactly<TimeoutCancellationException> {
            runTest {
                withTimeout(500.milliseconds) {
                    h.workflow("wf-outer") {
                        step("charge", timeout = 5.seconds, retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 3)) {
                            delay(10.seconds) // virtual — the OUTER timeout fires first
                            "never"
                        }
                    }
                }
            }
        }

        thrown.shouldBeInstanceOf<TimeoutCancellationException>()
        h.journal.failures shouldBe emptyList()
        h.journal.lookup(StepRef(WorkflowId("wf-outer"), "charge")) shouldBe null
    }

    test("the default INFINITE timeout never fires — long steps keep the pre-timeout semantics") {
        val h = TimeoutHarness()
        var result: String? = null

        runTest {
            result = h.workflow("wf-infinite") {
                step("charge", timeout = Duration.INFINITE) {
                    delay(365.days) // virtual — far beyond any finite timeout
                    "slow but fine"
                }
            }
        }

        result shouldBe "slow but fine"
        h.journal.failures shouldBe emptyList()
    }
})
