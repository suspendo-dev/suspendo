package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.fail
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeInstanceOf
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration

private class CustomSuspendoException(message: String, cause: Throwable? = null) : SuspendoException(message, cause)

class SuspendoExceptionSpec : FunSpec({

    val workflowId = WorkflowId("wf-errors")

    test("SuspendoException preserves message, optional cause, and is open for subclassing") {
        val plain = SuspendoException("plain failure")
        plain.shouldBeInstanceOf<RuntimeException>()
        plain.message shouldBe "plain failure"
        plain.cause shouldBe null

        val root = IllegalArgumentException("bad input")
        val wrapped = CustomSuspendoException("wrapped failure", root)
        wrapped.shouldBeInstanceOf<SuspendoException>()
        wrapped.message shouldBe "wrapped failure"
        wrapped.cause.shouldBeSameInstanceAs(root)
    }

    test("DuplicateStepException is catchable as SuspendoException") {
        val thrown = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                step("charge") { "1" }
                step("charge") { "2" }
            }
        }
        val duplicate = thrown.shouldBeInstanceOf<DuplicateStepException>()
        duplicate.workflowId shouldBe workflowId
        duplicate.stepName shouldBe "charge"
    }

    test("DuplicateTimerException is catchable as SuspendoException") {
        val thrown = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                delayUntil("remind", Duration.ZERO)
                delayUntil("remind", Duration.ZERO)
            }
        }
        val duplicate = thrown.shouldBeInstanceOf<DuplicateTimerException>()
        duplicate.workflowId shouldBe workflowId
        duplicate.timerName shouldBe "remind"
    }

    test("StepRetriesExhaustedException is catchable as SuspendoException with structured fields intact") {
        val failures = listOf(IllegalStateException("attempt-1"), IllegalStateException("attempt-2"))
        var calls = 0

        val thrown = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, InMemoryJournal(), delay = {}) {
                step("charge", retry = RetryPolicy.fixed(KotlinDuration.ZERO, maxAttempts = 2)) {
                    throw failures[calls++]
                }
            }
        }
        val exhausted = thrown.shouldBeInstanceOf<StepRetriesExhaustedException>()
        exhausted.workflowId shouldBe workflowId
        exhausted.stepName shouldBe "charge"
        exhausted.attempts shouldBe 2
        exhausted.causes shouldBe failures
        exhausted.cause.shouldBeSameInstanceAs(failures.last())
    }

    test("PayloadDecodeException is catchable as SuspendoException") {
        val thrown = shouldThrow<SuspendoException> {
            JsonStepCodec().decode<Int>("not-an-int")
        }
        thrown.shouldBeInstanceOf<PayloadDecodeException>()
    }

    test("SideEffectOutcomeUnknownException and SideEffectFailedException are catchable as SuspendoException") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        journal.recordIntent(ref, "key-err")

        val unknown = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, journal) { sideEffect("charge", "key-err") { "ok" } }
        }
        unknown.shouldBeInstanceOf<SideEffectOutcomeUnknownException>().idempotencyKey shouldBe "key-err"

        journal.failSideEffect(ref, "declined")
        val failed = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, journal) { sideEffect("charge", "key-err") { "ok" } }
        }
        failed.shouldBeInstanceOf<SideEffectFailedException>().errorMessage shouldBe "declined"
    }

    test("WorkflowYieldedException is outside SuspendoException so error handlers do not swallow durable sleeps") {
        val clock = VirtualClock(startAt = Instant.parse("2026-01-01T00:00:00Z"))

        val yielded = shouldThrowExactly<WorkflowYieldedException> {
            try {
                Suspendo.workflow(workflowId, InMemoryJournal(), clock) {
                    delayUntil("remind", Duration.ofHours(1))
                }
            } catch (e: SuspendoException) {
                fail("WorkflowYieldedException must not be caught by a SuspendoException handler: $e")
            }
        }
        yielded.shouldNotBeInstanceOf<SuspendoException>()
        yielded.workflowId shouldBe workflowId
        yielded.reason shouldBe YieldReason.Timer(TimerRef(workflowId, "remind"))
    }

    test("WorkflowYieldedException for signal waits is also outside SuspendoException") {
        val yielded = shouldThrowExactly<WorkflowYieldedException> {
            try {
                Suspendo.workflow(workflowId, InMemoryJournal()) {
                    awaitSignal<String>("manager-approval")
                }
            } catch (e: SuspendoException) {
                fail("WorkflowYieldedException must not be caught by a SuspendoException handler: $e")
            }
        }
        yielded.shouldNotBeInstanceOf<SuspendoException>()
        yielded.workflowId shouldBe workflowId
        yielded.timer shouldBe null
        yielded.reason shouldBe YieldReason.Signal(SignalWaitRef(workflowId, "manager-approval"), "manager-approval")
    }

    test("DuplicateSignalWaitException is catchable as SuspendoException") {
        val journal = InMemoryJournal()
        Suspendo.sendSignal(journal, workflowId, "approval", "ok")
        val thrown = shouldThrow<SuspendoException> {
            Suspendo.workflow(workflowId, journal) {
                awaitSignal<String>("approval")
                awaitSignal<String>("approval")
            }
        }
        val duplicate = thrown.shouldBeInstanceOf<DuplicateSignalWaitException>()
        duplicate.workflowId shouldBe workflowId
        duplicate.waitName shouldBe "approval"
    }

    test("single-attempt step failures propagate user exceptions without wrapping in SuspendoException") {
        val userFailure = IllegalStateException("domain error")

        val thrown = shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                step("charge") { throw userFailure }
            }
        }
        thrown.shouldBeSameInstanceAs(userFailure)
        thrown.shouldNotBeInstanceOf<SuspendoException>()
    }
})
