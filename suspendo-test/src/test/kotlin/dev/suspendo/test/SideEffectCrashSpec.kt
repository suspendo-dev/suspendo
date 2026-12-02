package dev.suspendo.test

import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectOutcomeUnknownException
import dev.suspendo.core.SideEffectRecoveryPolicy
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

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
})
