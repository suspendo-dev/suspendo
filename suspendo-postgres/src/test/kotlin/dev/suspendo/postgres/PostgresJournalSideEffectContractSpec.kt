package dev.suspendo.postgres

import dev.suspendo.core.SideEffectOutcomeUnknownException
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractSideEffectJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.UUID

/**
 * The canonical side-effect journal contract ([AbstractSideEffectJournalContract], D12/D13)
 * against a real Postgres (Testcontainers) plus Postgres-specific assertions: `jsonb`
 * normalization, concurrent `recordIntent` race atomicity, end-to-end W4 fail-closed replay,
 * and unit-level corrupt-status mapping guard.
 */
class PostgresJournalSideEffectContractSpec : AbstractSideEffectJournalContract({
    if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null
}) {
    init {
        test("SideEffectRow rejects an unknown status loudly") {
            val corrupt = SideEffectRow("wf-1", "charge", "key-1", "BOGUS", null, null)
            shouldThrow<IllegalStateException> { corrupt.toRecord() }
        }

        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("completed payload is stored as jsonb and normalized by Postgres") {
                val ref = StepRef(WorkflowId("se-pg-jsonb-${UUID.randomUUID()}"), "charge")
                journal.recordIntent(ref, "key-jsonb")
                journal.completeSideEffect(ref, """{"currency":"EUR","amount":42}""")
                journal.lookupSideEffect(ref)?.payload shouldBe """{"amount": 42, "currency": "EUR"}"""
            }

            test("concurrent recordIntent race lets exactly one writer create and pins the winner's key") {
                val ref = StepRef(WorkflowId("se-pg-race-${UUID.randomUUID()}"), "charge")
                val gate = CompletableDeferred<Unit>()
                val results = coroutineScope {
                    val first = async { gate.await(); journal.recordIntent(ref, "key-worker-a") }
                    val second = async { gate.await(); journal.recordIntent(ref, "key-worker-b") }
                    gate.complete(Unit)
                    awaitAll(first, second)
                }

                results.count { it.created } shouldBe 1
                results.count { !it.created } shouldBe 1
                val winnerKey = results.single { it.created }.record.idempotencyKey
                results.map { it.record.idempotencyKey }.toSet() shouldBe setOf(winnerKey)
            }

            test("end-to-end W4 replay on Postgres fails closed with persisted key, then allowRetry unblocks replay") {
                val wfId = WorkflowId("se-pg-e2e-${UUID.randomUUID()}")
                val ref = StepRef(wfId, "charge")
                journal.recordIntent(ref, "pg-key-42")
                var calls = 0

                val unknown = shouldThrowExactly<SideEffectOutcomeUnknownException> {
                    Suspendo.workflow(wfId, journal) {
                        sideEffect("charge", "pg-key-42") { calls++; """{"ok":true}""" }
                    }
                }
                calls shouldBe 0
                unknown.idempotencyKey shouldBe "pg-key-42"
                journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.INTENT_RECORDED

                journal.allowRetry(ref) shouldBe SideEffectResolutionResult.RESOLVED
                val completed = Suspendo.workflow(wfId, journal) {
                    sideEffect("charge", "pg-key-42") { calls++; """{"ok":true}""" }
                }
                calls shouldBe 1
                completed shouldBe """{"ok":true}"""
                journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.COMPLETED
            }

            test("resolution ops refuse LIVE_LEASE while a workflow lease is active and succeed once expired") {
                val wfId = WorkflowId("se-pg-lease-${UUID.randomUUID()}")
                val stepRef = StepRef(wfId, "prepare")
                val seRef = StepRef(wfId, "charge")
                journal.markRunning(stepRef)
                journal.recordIntent(seRef, "pg-lease-key")

                journal.resolveCompleted(seRef, """{"ok":true}""") shouldBe SideEffectResolutionResult.LIVE_LEASE
                journal.resolveFailed(seRef, "declined") shouldBe SideEffectResolutionResult.LIVE_LEASE
                journal.allowRetry(seRef) shouldBe SideEffectResolutionResult.LIVE_LEASE
                journal.lookupSideEffect(seRef)?.status shouldBe SideEffectStatus.INTENT_RECORDED

                TestPostgres.shiftLease(stepRef, offsetSeconds = -10)
                journal.resolveCompleted(seRef, """{"ok":true}""") shouldBe SideEffectResolutionResult.RESOLVED
                journal.lookupSideEffect(seRef)?.status shouldBe SideEffectStatus.COMPLETED
            }
        }
    }
}
