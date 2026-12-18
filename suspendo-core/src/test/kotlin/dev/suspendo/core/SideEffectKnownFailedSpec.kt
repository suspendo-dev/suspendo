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
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Deterministic specs for the known-failed outcome predicate `isOutcomeKnownFailed`
 * (design notes D12 deferred follow-up, issue #290): a matched body failure under
 * `FAIL_WITH_MANUAL_RESOLUTION` records the terminal `FAILED` verdict and throws
 * [SideEffectFailedException] instead of escalating to manual resolution — while
 * unmatched failures, engine timeouts, cancellations, and pre-existing
 * `INTENT_RECORDED` replays keep the fail-closed behavior, and the default
 * `{ false }` changes nothing for current users.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SideEffectKnownFailedSpec : FunSpec({

    val workflowId = WorkflowId("order-290")

    test("matched body failure records FAILED verdict and throws SideEffectFailedException, not unknown escalation") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        val cardDeclined = IllegalStateException("card declined")
        var predicateCalls = 0

        val failed = shouldThrowExactly<SideEffectFailedException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-known", isOutcomeKnownFailed = { cause ->
                    predicateCalls++
                    cause is IllegalStateException
                }) { throw cardDeclined }
            }
        }
        predicateCalls shouldBe 1
        failed.workflowId shouldBe workflowId
        failed.stepName shouldBe "charge"
        failed.idempotencyKey shouldBe "key-known"
        failed.errorMessage shouldBe "card declined"
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.FAILED
        journal.lookupSideEffect(ref)?.errorMessage shouldBe "card declined"

        // the verdict is terminal: replay throws SideEffectFailedException without re-running the block
        var runs = 0
        val replayed = shouldThrowExactly<SideEffectFailedException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-known", isOutcomeKnownFailed = { true }) { runs++; "never" }
            }
        }
        runs shouldBe 0
        replayed.errorMessage shouldBe "card declined"
    }

    test("unmatched body failure still escalates to SideEffectOutcomeUnknownException leaving INTENT_RECORDED") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        val socketReset = IllegalStateException("socket reset")

        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-unmatched", isOutcomeKnownFailed = { it is NullPointerException }) {
                    throw socketReset
                }
            }
        }
        unknown.idempotencyKey shouldBe "key-unmatched"
        unknown.cause.shouldBeSameInstanceAs(socketReset)
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("ENGINE_TIMEOUT never routes through the predicate — outcome stays unknown with StepTimedOutException cause") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        var predicateCalls = 0

        val timedOut = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            runTest {
                Suspendo.workflow(workflowId, journal) {
                    sideEffect(
                        "charge",
                        "key-timeout",
                        timeout = 100.milliseconds,
                        isOutcomeKnownFailed = { cause ->
                            predicateCalls++
                            true // would match anything — including StepTimedOutException
                        },
                    ) {
                        delay(5.seconds)
                        "never"
                    }
                }
            }
        }
        predicateCalls shouldBe 0
        timedOut.idempotencyKey shouldBe "key-timeout"
        timedOut.cause.shouldBeInstanceOf<StepTimedOutException>()
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("external cancellation (D9) never routes through the predicate — CancellationException propagates, INTENT_RECORDED untouched") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        val caught = CompletableDeferred<Throwable>()
        var predicateCalls = 0
        var entered = false

        runTest {
            val job = launch {
                try {
                    Suspendo.workflow(workflowId, journal) {
                        sideEffect(
                            "charge",
                            "key-cancel",
                            timeout = 10.seconds,
                            isOutcomeKnownFailed = { predicateCalls++; true },
                        ) {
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
            predicateCalls shouldBe 0
            journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
        }
    }

    test("replay of an INTENT_RECORDED row escalates unknown even with a matching predicate — nothing in-process to classify") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        journal.recordIntent(ref, "key-orphan")
        var predicateCalls = 0
        var runs = 0

        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-orphan", isOutcomeKnownFailed = { predicateCalls++; true }) {
                    runs++; "never"
                }
            }
        }
        unknown.idempotencyKey shouldBe "key-orphan"
        runs shouldBe 0
        predicateCalls shouldBe 0
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("IDEMPOTENT_RETRY ignores the predicate — a matched single-attempt failure propagates unchanged") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        val remoteDown = IllegalStateException("503 down")
        var predicateCalls = 0

        val propagated = shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect(
                    "charge",
                    "key-retry",
                    onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                    isOutcomeKnownFailed = { predicateCalls++; true },
                ) { throw remoteDown }
            }
        }
        propagated.shouldBeSameInstanceAs(remoteDown)
        predicateCalls shouldBe 0
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }

    test("default { false } changes nothing — an unmatched-by-default failure escalates exactly as before") {
        val journal = InMemoryJournal()
        val ref = StepRef(workflowId, "charge")
        val transportError = IllegalStateException("socket reset")

        val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(workflowId, journal) {
                sideEffect("charge", "key-default") { throw transportError }
            }
        }
        unknown.idempotencyKey shouldBe "key-default"
        unknown.cause.shouldBeSameInstanceAs(transportError)
        journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED
    }
})
