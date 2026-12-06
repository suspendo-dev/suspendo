package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/** Deterministic specs for the D12 `maxKeyAge` guardrail on [WorkflowContext.sideEffect]. */
class SideEffectMaxKeyAgeSpec : FunSpec({

    test("non-positive maxKeyAge fails fast at call site") {
        val workflowId = WorkflowId("wf-invalid-age")
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                sideEffect("charge", "key-1", maxKeyAge = Duration.ZERO) { "ok" }
            }
        }
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(workflowId, InMemoryJournal()) {
                sideEffect("charge", "key-1", maxKeyAge = (-5).seconds) { "ok" }
            }
        }
    }

    test("maxKeyAge escalates stale INTENT_RECORDED to SideEffectOutcomeUnknownException even under IDEMPOTENT_RETRY") {
        var now = Instant.parse("2026-01-01T00:00:00Z")
        val clock = Clock { now }
        val journal = InMemoryJournal(clock = clock)
        val freshRef = StepRef(WorkflowId("wf-fresh"), "charge")
        val staleRef = StepRef(WorkflowId("wf-stale"), "charge")
        journal.recordIntent(freshRef, "key-fresh")
        journal.recordIntent(staleRef, "key-stale")

        // Within maxKeyAge (30m <= 1h): IDEMPOTENT_RETRY succeeds using the persisted key
        now = now.plus(30.minutes.toJavaDuration())
        var freshRuns = 0
        val freshResult = Suspendo.workflow(freshRef.workflowId, journal, clock = clock) {
            sideEffect("charge", "ignored", SideEffectRecoveryPolicy.IDEMPOTENT_RETRY, maxKeyAge = 1.hours) { key ->
                freshRuns++
                """{"key":"$key"}"""
            }
        }
        freshRuns shouldBe 1
        freshResult shouldBe """{"key":"key-fresh"}"""

        // Past maxKeyAge (2h > 1h): fails fast without executing block, while already-COMPLETED ignores maxKeyAge
        now = now.plus(90.minutes.toJavaDuration())
        var staleRuns = 0
        val staleError = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(staleRef.workflowId, journal, clock = clock) {
                sideEffect("charge", "ignored", SideEffectRecoveryPolicy.IDEMPOTENT_RETRY, maxKeyAge = 1.hours) {
                    staleRuns++
                    "must-not-run"
                }
            }
        }
        staleRuns shouldBe 0
        staleError.idempotencyKey shouldBe "key-stale"

        Suspendo.workflow(freshRef.workflowId, journal, clock = clock) {
            sideEffect("charge", "ignored", SideEffectRecoveryPolicy.IDEMPOTENT_RETRY, maxKeyAge = 1.hours) {
                error("completed row must not re-run even past maxKeyAge")
            }
        } shouldBe """{"key":"key-fresh"}"""
    }

    test("maxKeyAge stops in-run retries once key age crosses the limit and fails closed when createdAt is absent") {
        var now = Instant.parse("2026-01-01T00:00:00Z")
        val clock = Clock { now }
        val journal = InMemoryJournal(clock = clock)
        var attempts = 0
        val escalated = shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(
                workflowId = WorkflowId("wf-backoff-expiry"),
                journal = journal,
                clock = clock,
                delay = { d -> now = now.plus(d.toJavaDuration()) },
            ) {
                sideEffect(
                    name = "charge",
                    idempotencyKey = "key-backoff",
                    onUnknownOutcome = SideEffectRecoveryPolicy.IDEMPOTENT_RETRY,
                    retry = RetryPolicy.fixed(2.hours, maxAttempts = 3),
                    maxKeyAge = 1.hours,
                ) {
                    attempts++
                    error("transient-503")
                }
            }
        }
        attempts shouldBe 1
        escalated.idempotencyKey shouldBe "key-backoff"
        escalated.cause?.message shouldBe "transient-503"

        val nullCreatedJournal = object : Journal by InMemoryJournal(), SideEffectJournal {
            private val record = SideEffectRecord(
                StepRef(WorkflowId("wf-null-ts"), "charge"),
                "key-no-ts",
                SideEffectStatus.INTENT_RECORDED,
                createdAt = null,
            )

            override suspend fun lookupSideEffect(ref: StepRef): SideEffectRecord = record

            override suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration =
                IntentRegistration(record, created = false)

            override suspend fun completeSideEffect(ref: StepRef, payload: String?) = Unit

            override suspend fun failSideEffect(ref: StepRef, message: String?) = Unit
        }
        shouldThrowExactly<SideEffectOutcomeUnknownException> {
            Suspendo.workflow(WorkflowId("wf-null-ts"), nullCreatedJournal, clock = clock) {
                sideEffect("charge", "key-no-ts", SideEffectRecoveryPolicy.IDEMPOTENT_RETRY, maxKeyAge = 1.hours) {
                    error("must not execute without createdAt")
                }
            }
        }.idempotencyKey shouldBe "key-no-ts"
    }
})
