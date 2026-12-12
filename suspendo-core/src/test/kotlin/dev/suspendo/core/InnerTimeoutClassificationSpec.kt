package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * The step-timeout classification (issue #243 finding 4): only the attempt's own
 * engine `withTimeout` becomes a [StepTimedOutException]. A `TimeoutCancellationException`
 * thrown by an **inner** `withTimeout` inside the body is a body failure — journaled
 * with its own message and rethrown unchanged — never attributed to the engine's
 * (possibly infinite) window.
 *
 * The windows here are real but tiny (the inner `withTimeout` fires after 5 ms, the
 * engine's after 100 ms), so the spec needs no virtual time — every wait is bounded
 * by a `withTimeout` that fires long before the slow window would.
 */
class InnerTimeoutClassificationSpec : FunSpec({

    test("an inner withTimeout firing under a live engine timeout fails with the body's own exception") {
        val h = harness()
        val failure = runCatchingThrowable {
            h.workflow("wf-inner") {
                step("s", timeout = 10.seconds) {
                    withTimeout(5.milliseconds) { delay(60.seconds) } // the inner window fires first
                    "never"
                }
            }
        }

        failure.shouldBeInstanceOf<TimeoutCancellationException>()
        // journaled with the body's own message, not the engine's 10s window
        h.journal.failures.map { it.message } shouldBe listOf(failure.message)
    }

    test("an inner withTimeout firing with no engine timeout is never reported after Infinity") {
        val h = harness()
        val failure = runCatchingThrowable {
            h.workflow("wf-inner-infinite") {
                step("s") {
                    withTimeout(5.milliseconds) { delay(60.seconds) }
                    "never"
                }
            }
        }

        failure.shouldBeInstanceOf<TimeoutCancellationException>()
        h.journal.failures.map { it.message } shouldBe listOf(failure.message)
    }

    test("the engine's own timeout still wins as StepTimedOutException") {
        val h = harness()
        val failure = runCatchingThrowable {
            h.workflow("wf-engine") {
                step("s", timeout = 100.milliseconds) {
                    withTimeout(60.seconds) { delay(10.seconds) } // the engine window fires first
                    "never"
                }
            }
        }

        failure.shouldBeInstanceOf<StepTimedOutException>()
        failure.timeout shouldBe 100.milliseconds
    }
})

private class InnerTimeoutJournal(private val delegate: Journal = InMemoryJournal()) : Journal by delegate {
    val failures = mutableListOf<StepOutcome.Failed>()
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        failures += outcome
        delegate.fail(ref, outcome)
    }
}

private class InnerTimeoutHarness {
    val journal = InnerTimeoutJournal()
    val clock = VirtualClock(Instant.ofEpochSecond(0))

    suspend fun <T> workflow(id: String, block: suspend WorkflowContext.() -> T): T =
        Suspendo.workflow(WorkflowId(id), journal, clock, delay = {}, block = block)
}

private fun harness() = InnerTimeoutHarness()

private suspend fun runCatchingThrowable(block: suspend () -> Unit): Throwable =
    try {
        block()
        error("expected the block to throw")
    } catch (failure: Throwable) {
        failure
    }
