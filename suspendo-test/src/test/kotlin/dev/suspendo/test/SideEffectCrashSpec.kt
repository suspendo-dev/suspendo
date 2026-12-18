package dev.suspendo.test

import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectOutcomeUnknownException
import dev.suspendo.core.SideEffectRecoveryPolicy
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.toJavaDuration

/**
 * End-to-end crash-injection specs for [WorkflowRun.sideEffect] via [TestWorkflowEngine]
 * proving W1, W3/W4 fail-closed default, W3/W4 key-pinned retry, and W5 replay skip.
 */
class SideEffectCrashSpec : FunSpec({

    test("W3/W4 fail-closed default: intent persisted then crash raises SideEffectOutcomeUnknownException on replay") {
        val journal = InMemoryJournal()
        val engine = TestWorkflowEngine(journal = journal)
        val workflowId = WorkflowId("order-fail-closed")
        var remoteCharges = 0

        val thrown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            engine.runWorkflow(workflowId) {
                sideEffect("charge", "order-fail-closed:charge") {
                    remoteCharges++
                    simulateCrash() // dies after intent persisted and remote mutated, before outcome journaled
                    """{"chargeId":"ch_1"}"""
                }
            }
        }

        remoteCharges shouldBe 1 // block NEVER re-executed on replay
        thrown.workflowId shouldBe workflowId
        thrown.stepName shouldBe "charge"
        thrown.idempotencyKey shouldBe "order-fail-closed:charge"
        journal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("simulated crash never routes through isOutcomeKnownFailed — replay escalates unknown, verdict never FAILED") {
        val journal = InMemoryJournal()
        val engine = TestWorkflowEngine(journal = journal)
        val workflowId = WorkflowId("order-known-failed-crash")
        val ref = StepRef(workflowId, "charge")
        var predicateCalls = 0
        var remoteCharges = 0

        val thrown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            engine.runWorkflow(workflowId) {
                sideEffect(
                    "charge",
                    "order-known-failed-crash:charge",
                    isOutcomeKnownFailed = { cause ->
                        predicateCalls++
                        true // would match anything — a crash must not become a known-failed verdict
                    },
                ) {
                    remoteCharges++
                    simulateCrash() // a cancellation exiting the engine (D9), not a definitive body failure
                    """{"chargeId":"ch_1"}"""
                }
            }
        }

        remoteCharges shouldBe 1 // block NEVER re-executed on replay
        predicateCalls shouldBe 0 // the crash exited as a cancellation — never classified by the predicate
        thrown.idempotencyKey shouldBe "order-known-failed-crash:charge"
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("W3/W4 pinned mode: intent persisted -> simulated crash -> replay re-executes once with exact persisted key") {
        val journal = InMemoryJournal()
        val engine = TestWorkflowEngine(journal = journal)
        val workflowId = WorkflowId("order-pinned")
        val remoteByKey = mutableMapOf<String, String>()
        var attempts = 0

        val result = engine.runWorkflow(workflowId) {
            // Simulate a caller passing a non-deterministic key per invocation: engine pins attempt 1's key
            val candidateKey = "attempt-key-${attempts + 1}"
            sideEffect(
                name = "charge",
                idempotencyKey = candidateKey,
                onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
            ) { persistedKey ->
                attempts++
                val receipt = remoteByKey.getOrPut(persistedKey) { """{"chargeId":"ch_1"}""" }
                if (attempts == 1) simulateCrash()
                receipt
            }
        }

        attempts shouldBe 2 // initial crashed attempt + exactly one replay
        remoteByKey.keys shouldBe setOf("attempt-key-1") // replay reused the persisted key
        result shouldBe """{"chargeId":"ch_1"}"""
        (journal as SideEffectJournal).lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe
            SideEffectStatus.COMPLETED

        // Subsequent replay skips the block entirely
        val replayed = engine.runWorkflow(workflowId) {
            sideEffect("charge", "never-used", onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY) {
                attempts++
                error("must not re-run")
            }
        }
        attempts shouldBe 2
        replayed shouldBe """{"chargeId":"ch_1"}"""
    }

    test("W1 and W5: crash before intent runs once, and crash after completion skips block on replay") {
        val engine = TestWorkflowEngine()
        val workflowId = WorkflowId("order-w1-w5")
        var preCrashDone = false
        var postCrashDone = false
        var chargeRuns = 0

        val result = engine.runWorkflow(workflowId) {
            if (!preCrashDone) {
                preCrashDone = true
                simulateCrash() // W1: before intent commits
            }
            val receipt = sideEffect("charge", "key-w1-w5") {
                chargeRuns++
                """{"chargeId":"ch_ok"}"""
            }
            if (!postCrashDone) {
                postCrashDone = true
                simulateCrash() // W5: after COMPLETED commits
            }
            val notified = step("notify") { "sent:$receipt" }
            notified
        }

        chargeRuns shouldBe 1
        result shouldBe """sent:{"chargeId":"ch_ok"}"""
    }

    test("maxKeyAge fails fast after crash past TTL even in IDEMPOTENT_RETRY mode, and allowRetry unblocks replay") {
        val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
        val journal = InMemoryJournal(clock = clock)
        val engine = TestWorkflowEngine(journal = journal, clock = clock)
        val workflowId = WorkflowId("order-max-key-age")
        val ref = StepRef(workflowId, "charge")
        var dispatches = 0

        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            engine.runWorkflow(workflowId) {
                sideEffect(
                    name = "charge",
                    idempotencyKey = "stripe-key-1",
                    onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                    maxKeyAge = 24.hours,
                ) {
                    dispatches++
                    clock.advanceBy(25.hours.toJavaDuration()) // orphaned past Stripe's 24h TTL before replay
                    simulateCrash()
                    """{"chargeId":"ch_1"}"""
                }
            }
        }

        dispatches shouldBe 1 // replay refused to reuse expired key
        unknown.idempotencyKey shouldBe "stripe-key-1"
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED

        // Operator verifies no remote charge occurred and allows a fresh retry
        journal.allowRetry(ref) shouldBe SideEffectResolutionResult.RESOLVED
        val recovered = engine.runWorkflow(workflowId) {
            sideEffect(
                name = "charge",
                idempotencyKey = "stripe-key-2",
                onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                maxKeyAge = 24.hours,
            ) { persistedKey ->
                dispatches++
                """{"key":"$persistedKey"}"""
            }
        }
        dispatches shouldBe 2
        recovered shouldBe """{"key":"stripe-key-2"}"""
    }
})
