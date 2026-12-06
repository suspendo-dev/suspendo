package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class ChargeReceipt(val chargeId: String, val amount: Int)

private class StepOnlyJournal(private val delegate: Journal = InMemoryJournal()) : Journal by delegate

private class CrashingSideEffectJournal(
    private val delegate: InMemoryJournal = InMemoryJournal(),
) : Journal by delegate, SideEffectJournal by delegate {
    var crashBeforeIntent = false
    var crashOnComplete = false

    override suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration {
        check(!crashBeforeIntent) { "simulated crash before intent commit (W1)" }
        return delegate.recordIntent(ref, idempotencyKey)
    }

    override suspend fun completeSideEffect(ref: StepRef, payload: String?) {
        check(!crashOnComplete) { "simulated crash before outcome commit (W4)" }
        delegate.completeSideEffect(ref, payload)
    }
}

/**
 * Deterministic tests covering all five D12 crash windows (W1–W5), D9 external
 * cancellation, D11 per-step timeout, fail-closed default vs key-pinned retry,
 * D7 codec round-trip, and call-site guardrails. Zero real sleeps.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SideEffectEngineSpec : FunSpec({

    val workflowId = WorkflowId("order-42")

    test("W1 — crash before intent commits leaves no intent and replay executes once") {
        val journal = CrashingSideEffectJournal().apply { crashBeforeIntent = true }
        var remoteCalls = 0

        shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-w1") { remoteCalls++; """{"ok":true}""" }
            }
        }
        remoteCalls shouldBe 0
        journal.lookupSideEffect(StepRef(workflowId, "charge")) shouldBe null

        journal.crashBeforeIntent = false
        val result = Suspendo.workflow(workflowId, journal) {
            sideEffect("charge", "key-w1") { key -> remoteCalls++; """{"key":"$key"}""" }
        }
        remoteCalls shouldBe 1
        result shouldBe """{"key":"key-w1"}"""
        journal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.COMPLETED
    }

    test("W2 — crash after intent commits before remote call fails closed on replay (and retries in pinned mode)") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        journal.recordIntent(ref, "key-w2")
        var remoteCalls = 0

        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-w2") { remoteCalls++; """{"ok":true}""" }
            }
        }
        unknown.workflowId shouldBe workflowId
        unknown.stepName shouldBe "charge"
        unknown.idempotencyKey shouldBe "key-w2"
        remoteCalls shouldBe 0

        val recovered = Suspendo.workflow(workflowId, journal) {
            sideEffect("charge", "different-key", onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY) { key ->
                remoteCalls++
                """{"key":"$key"}"""
            }
        }
        remoteCalls shouldBe 1
        recovered shouldBe """{"key":"key-w2"}"""
    }

    test("W3 — fail-closed wraps thrown error and per-step timeout into SideEffectOutcomeUnknownException keeping INTENT_RECORDED") {
        val errorJournal = InMemoryJournal()
        val transportError = IllegalStateException("socket reset")
        val thrown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, errorJournal) {
                sideEffect("charge", "key-err") { throw transportError }
            }
        }
        thrown.idempotencyKey shouldBe "key-err"
        thrown.cause.shouldBeSameInstanceAs(transportError)
        errorJournal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED

        val timeoutJournal = InMemoryJournal()
        val timedOut = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            runTest {
                Suspendo.workflow(workflowId, timeoutJournal) {
                    sideEffect("charge", "key-timeout", timeout = 100.milliseconds) {
                        delay(5.seconds)
                        "never"
                    }
                }
            }
        }
        timedOut.idempotencyKey shouldBe "key-timeout"
        timedOut.cause.shouldBeInstanceOf<StepTimedOutException>()
        timeoutJournal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("W3 — IDEMPOTENT_RETRY retries timeouts and errors with the exact persisted key, and surfaces exhaustion") {
        val journal = InMemoryJournal()
        val seenKeys = mutableListOf<String>()
        val delays = mutableListOf<Duration>()
        var result: String? = null

        runTest {
            result = Suspendo.workflow(workflowId, journal, delay = { delays += it }) {
                sideEffect(
                    name = "charge",
                    idempotencyKey = "key-retry",
                    onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                    timeout = 100.milliseconds,
                    retry = RetryPolicy.fixed(25.milliseconds, maxAttempts = 3),
                ) { persistedKey ->
                    seenKeys += persistedKey
                    if (seenKeys.size == 1) delay(5.seconds)
                    if (seenKeys.size == 2) error("503")
                    """{"ok":true}"""
                }
            }
        }
        result shouldBe """{"ok":true}"""
        seenKeys shouldBe listOf("key-retry", "key-retry", "key-retry")
        delays shouldBe listOf(25.milliseconds, 25.milliseconds)

        val exhaustedJournal = InMemoryJournal()
        val exhausted = shouldThrowExactly<StepRetriesExhaustedException> {
            Suspendo.workflow(workflowId, exhaustedJournal, delay = {}) {
                sideEffect(
                    name = "charge",
                    idempotencyKey = "key-exhausted",
                    onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                    retry = RetryPolicy.fixed(Duration.ZERO, maxAttempts = 2),
                ) { error("down") }
            }
        }
        exhausted.attempts shouldBe 2
        exhaustedJournal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED

        val singleJournal = InMemoryJournal()
        val original = IllegalStateException("single-attempt failure")
        val propagated = shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, singleJournal) {
                sideEffect("charge", "key-single", onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY) {
                    throw original
                }
            }
        }
        propagated.shouldBeSameInstanceAs(original)
        singleJournal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("W3 — external cancellation (D9) propagates CancellationException leaving INTENT_RECORDED untouched") {
        val journal = InMemoryJournal()
        val caught = CompletableDeferred<Throwable>()
        var entered = false

        runTest {
            val job = launch {
                try {
                    Suspendo.workflow(workflowId, journal) {
                        sideEffect("charge", "key-cancel", timeout = 10.seconds) {
                            entered = true
                            awaitCancellation()
                        }
                    }
                } catch (t: Throwable) {
                    caught.complete(t)
                }
            }
            runCurrent()
            entered shouldBe true
            job.cancel()
            runCurrent()

            caught.await().shouldBeInstanceOf<CancellationException>()
            journal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED
        }
    }

    test("W4 — crash after remote committed and before outcome persisted never double-executes under fail-closed default") {
        val journal = CrashingSideEffectJournal().apply { crashOnComplete = true }
        var remoteCharges = 0

        shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-w4") {
                    remoteCharges++
                    """{"chargeId":"ch_1"}"""
                }
            }
        }
        remoteCharges shouldBe 1
        journal.lookupSideEffect(StepRef(workflowId, "charge"))?.status shouldBe SideEffectStatus.INTENT_RECORDED

        journal.crashOnComplete = false
        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-w4") {
                    remoteCharges++
                    """{"chargeId":"ch_2"}"""
                }
            }
        }
        unknown.idempotencyKey shouldBe "key-w4"
        remoteCharges shouldBe 1
    }

    test("W4 — IDEMPOTENT_RETRY replays with the canonical persisted key even if caller passes a fresh key") {
        val journal = CrashingSideEffectJournal().apply { crashOnComplete = true }
        val remoteByKey = mutableMapOf<String, String>()
        var dispatchCount = 0

        shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "pinned-key-1", onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY) { key ->
                    dispatchCount++
                    remoteByKey.getOrPut(key) { """{"chargeId":"ch_$dispatchCount"}""" }
                }
            }
        }

        journal.crashOnComplete = false
        val replayed = Suspendo.workflow(workflowId, journal) {
            sideEffect("charge", "new-random-key", onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY) { key ->
                dispatchCount++
                remoteByKey.getOrPut(key) { """{"chargeId":"ch_$dispatchCount"}""" }
            }
        }
        dispatchCount shouldBe 2
        remoteByKey.keys shouldBe setOf("pinned-key-1")
        replayed shouldBe """{"chargeId":"ch_1"}"""
    }

    test("W5 — completed outcome (including null and D7 codec JSON) skips block on replay") {
        val journal = InMemoryJournal()
        val codec = JsonStepCodec()
        var chargeRuns = 0
        var auditRuns = 0

        val first = Suspendo.workflow(workflowId, journal) {
            val encoded = sideEffect("charge") { key ->
                chargeRuns++
                key shouldBe "order-42:charge"
                codec.encode(ChargeReceipt("ch_42", 100))
            }
            val audit = sideEffect("audit") { auditRuns++; null }
            audit shouldBe null
            codec.decode<ChargeReceipt>(requireNotNull(encoded))
        }
        val second = Suspendo.workflow(workflowId, journal) {
            val encoded = sideEffect("charge") { chargeRuns++; error("must not re-run") }
            val audit = sideEffect("audit") { auditRuns++; error("must not re-run") }
            audit shouldBe null
            codec.decode<ChargeReceipt>(requireNotNull(encoded))
        }

        chargeRuns shouldBe 1
        auditRuns shouldBe 1
        first shouldBe ChargeReceipt("ch_42", 100)
        second shouldBe first
    }

    test("replay of operator-resolved FAILED side effect throws SideEffectFailedException without running block") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        journal.recordIntent(ref, "key-failed")
        journal.failSideEffect(ref, "card declined")
        var runs = 0

        val failed = shouldThrowExactly<SideEffectFailedException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-failed") { runs++; "never" }
            }
        }
        runs shouldBe 0
        failed.workflowId shouldBe workflowId
        failed.stepName shouldBe "charge"
        failed.idempotencyKey shouldBe "key-failed"
        failed.errorMessage shouldBe "card declined"
    }

    test("guardrails: incapable journal, invalid retry+policy, blank key, and duplicate step name fail fast") {
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(workflowId, StepOnlyJournal()) {
                sideEffect("charge", "key-1") { "ok" }
            }
        }
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                sideEffect("charge", "key-1", retry = RetryPolicy.fixed(Duration.ZERO, maxAttempts = 2)) { "ok" }
            }
        }
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                sideEffect("charge", "   ") { "ok" }
            }
        }
        val dup = shouldThrowExactly<DuplicateStepException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                step("charge") { "1" }
                sideEffect("charge", "key-1") { "2" }
            }
        }
        dup.stepName shouldBe "charge"
    }
})
