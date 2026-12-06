package dev.suspendo.test

import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The canonical write-ahead side-effect journal contract (design notes D12/D13)
 * as a shared Kotest base: every [SideEffectJournal] backend (`InMemoryJournal`,
 * `PostgresJournal`, `SqliteJournal`) must satisfy these cases.
 *
 * Completed payload comparisons use semantic JSON equality (D13) so normalizing
 * backends (Postgres `jsonb`) and verbatim backends (SQLite `TEXT`, in-memory)
 * share one contract; byte-exact format assertions stay backend-specific. The
 * payload contract is any `String?` (D13 amendment, issue #191): the two literal
 * round-trip cases pin that a plain-text payload, or one containing U+0000, is
 * completed and looked up losslessly.
 *
 * The factory may return `null` when the backend is unavailable (e.g. no Docker
 * daemon for Postgres specs) — no cases register then.
 */
public abstract class AbstractSideEffectJournalContract(
    newJournal: () -> SideEffectJournal?,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        fun newRef(step: String): StepRef = StepRef(WorkflowId("se-${UUID.randomUUID()}"), step)

        test("an unrecorded side effect has no record") {
            journal.lookupSideEffect(newRef("charge")).shouldBeNull()
        }

        test("first recordIntent commits INTENT_RECORDED with created = true and non-null createdAt") {
            val ref = newRef("charge")
            val expected = SideEffectRecord(ref, "key-1", SideEffectStatus.INTENT_RECORDED)

            val reg = journal.recordIntent(ref, "key-1")
            reg.created shouldBe true
            reg.record.createdAt.shouldNotBeNull()
            reg.record.copy(createdAt = null) shouldBe expected

            val lookedUp = journal.lookupSideEffect(ref).shouldNotBeNull()
            lookedUp.createdAt.shouldNotBeNull()
            lookedUp.copy(createdAt = null) shouldBe expected
        }

        test("repeat recordIntent returns created = false and preserves the original idempotencyKey") {
            val ref = newRef("charge")
            val first = journal.recordIntent(ref, "original-key")
            first.created shouldBe true
            first.record.copy(createdAt = null) shouldBe
                SideEffectRecord(ref, "original-key", SideEffectStatus.INTENT_RECORDED)

            val second = journal.recordIntent(ref, "fresh-random-key")
            second.created shouldBe false
            second.record.copy(createdAt = null) shouldBe
                SideEffectRecord(ref, "original-key", SideEffectStatus.INTENT_RECORDED)
            journal.lookupSideEffect(ref)?.idempotencyKey shouldBe "original-key"
        }

        test("completeSideEffect transitions INTENT_RECORDED to COMPLETED preserving JSON payload semantically") {
            val ref = newRef("charge")
            journal.recordIntent(ref, "key-json")
            journal.completeSideEffect(ref, SE_COMPACT_PAYLOAD)

            val recorded = journal.lookupSideEffect(ref).shouldNotBeNull()
            recorded.status shouldBe SideEffectStatus.COMPLETED
            recorded.idempotencyKey shouldBe "key-json"
            recorded.errorMessage.shouldBeNull()
            Json.parseToJsonElement(recorded.payload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SE_COMPACT_PAYLOAD)
        }

        test("completeSideEffect with a null payload round-trips as null") {
            val ref = newRef("unit-effect")
            journal.recordIntent(ref, "key-null")
            journal.completeSideEffect(ref, null)

            journal.lookupSideEffect(ref).shouldNotBeNull().copy(createdAt = null) shouldBe
                SideEffectRecord(ref, "key-null", SideEffectStatus.COMPLETED, payload = null, errorMessage = null)
        }

        test("a side-effect payload that is not JSON round-trips literally") {
            // D13 amendment (issue #191): the payload contract is any String?,
            // so a plain-text payload must complete and look up verbatim
            val ref = newRef("notify")
            journal.recordIntent(ref, "key-raw")
            journal.completeSideEffect(ref, SE_NON_JSON_PAYLOAD)

            val recorded = journal.lookupSideEffect(ref).shouldNotBeNull()
            recorded.status shouldBe SideEffectStatus.COMPLETED
            recorded.payload shouldBe SE_NON_JSON_PAYLOAD
        }

        test("a side-effect payload containing U+0000 round-trips literally") {
            // U+0000 is unrepresentable in Postgres text/json — exact bytes back
            val ref = newRef("split")
            journal.recordIntent(ref, "key-nul")
            journal.completeSideEffect(ref, SE_NUL_PAYLOAD)

            journal.lookupSideEffect(ref).shouldNotBeNull().payload shouldBe SE_NUL_PAYLOAD
        }

        test("COMPLETED is terminal — duplicate completion, failure, and recordIntent never overwrite it") {
            val ref = newRef("charge")
            journal.recordIntent(ref, "key-terminal")
            journal.completeSideEffect(ref, SE_COMPACT_PAYLOAD)

            journal.completeSideEffect(ref, SE_OTHER_PAYLOAD)
            journal.failSideEffect(ref, "late failure")
            val registration = journal.recordIntent(ref, "key-new")

            registration.created shouldBe false
            registration.record.status shouldBe SideEffectStatus.COMPLETED
            registration.record.idempotencyKey shouldBe "key-terminal"
            registration.record.errorMessage.shouldBeNull()
            Json.parseToJsonElement(registration.record.payload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SE_COMPACT_PAYLOAD)
        }

        test("failSideEffect transitions INTENT_RECORDED to FAILED and can be superseded by completion") {
            val ref = newRef("notify")
            journal.recordIntent(ref, "key-fail")
            journal.failSideEffect(ref, "verified not sent")

            journal.lookupSideEffect(ref).shouldNotBeNull().copy(createdAt = null) shouldBe
                SideEffectRecord(ref, "key-fail", SideEffectStatus.FAILED, payload = null, errorMessage = "verified not sent")

            journal.completeSideEffect(ref, SE_COMPACT_PAYLOAD)
            val resolved = journal.lookupSideEffect(ref).shouldNotBeNull()
            resolved.status shouldBe SideEffectStatus.COMPLETED
            resolved.errorMessage.shouldBeNull()
            Json.parseToJsonElement(resolved.payload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SE_COMPACT_PAYLOAD)
        }

        test("side effects are scoped per workflow, not globally") {
            val first = newRef("charge")
            val second = newRef("charge")
            journal.recordIntent(first, "key-a")
            journal.completeSideEffect(first, SE_COMPACT_PAYLOAD)

            journal.lookupSideEffect(second).shouldBeNull()
            journal.recordIntent(second, "key-b").created shouldBe true
            journal.lookupSideEffect(second)?.idempotencyKey shouldBe "key-b"
            journal.lookupSideEffect(first)?.status shouldBe SideEffectStatus.COMPLETED
        }

        val ops = journal as? SideEffectResolutionOps
        if (ops != null) {
            test("resolveCompleted transitions INTENT_RECORDED to COMPLETED and rejects missing or already-resolved rows") {
                val missing = newRef("missing-complete")
                ops.resolveCompleted(missing, SE_COMPACT_PAYLOAD) shouldBe SideEffectResolutionResult.NOT_FOUND

                val ref = newRef("res-complete")
                val before = ops.countUnknownSideEffects()
                journal.recordIntent(ref, "key-res-complete")
                ops.countUnknownSideEffects() shouldBe before + 1
                ops.listUnknownSideEffects().any { it.ref == ref && it.createdAt != null }.shouldBeTrue()

                ops.resolveCompleted(ref, SE_COMPACT_PAYLOAD) shouldBe SideEffectResolutionResult.RESOLVED
                ops.countUnknownSideEffects() shouldBe before
                ops.listUnknownSideEffects().none { it.ref == ref }.shouldBeTrue()
                val resolved = journal.lookupSideEffect(ref).shouldNotBeNull()
                resolved.status shouldBe SideEffectStatus.COMPLETED
                Json.parseToJsonElement(resolved.payload.shouldNotBeNull()) shouldBe
                    Json.parseToJsonElement(SE_COMPACT_PAYLOAD)

                ops.resolveCompleted(ref, SE_OTHER_PAYLOAD) shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
                ops.resolveFailed(ref, "late") shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
                ops.allowRetry(ref) shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
            }

            test("resolveFailed transitions INTENT_RECORDED to FAILED and rejects already-resolved rows") {
                val missing = newRef("missing-fail")
                ops.resolveFailed(missing, "nope") shouldBe SideEffectResolutionResult.NOT_FOUND

                val ref = newRef("res-fail")
                val before = ops.countUnknownSideEffects()
                journal.recordIntent(ref, "key-res-fail")
                ops.countUnknownSideEffects() shouldBe before + 1

                ops.resolveFailed(ref, "verified declined") shouldBe SideEffectResolutionResult.RESOLVED
                ops.countUnknownSideEffects() shouldBe before
                journal.lookupSideEffect(ref).shouldNotBeNull().copy(createdAt = null) shouldBe
                    SideEffectRecord(ref, "key-res-fail", SideEffectStatus.FAILED, payload = null, errorMessage = "verified declined")

                ops.resolveFailed(ref, "second") shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
                ops.resolveCompleted(ref, SE_COMPACT_PAYLOAD) shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
                ops.allowRetry(ref) shouldBe SideEffectResolutionResult.ALREADY_RESOLVED
            }

            test("allowRetry deletes INTENT_RECORDED so a fresh intent can register and refuses missing rows") {
                val missing = newRef("missing-retry")
                ops.allowRetry(missing) shouldBe SideEffectResolutionResult.NOT_FOUND

                val ref = newRef("res-retry")
                val before = ops.countUnknownSideEffects()
                journal.recordIntent(ref, "key-v1")
                ops.countUnknownSideEffects() shouldBe before + 1
                ops.listUnknownSideEffects().any { it.ref == ref }.shouldBeTrue()

                ops.allowRetry(ref) shouldBe SideEffectResolutionResult.RESOLVED
                ops.countUnknownSideEffects() shouldBe before
                ops.listUnknownSideEffects().any { it.ref == ref }.shouldBeFalse()
                journal.lookupSideEffect(ref).shouldBeNull()

                val fresh = journal.recordIntent(ref, "key-v2")
                fresh.created shouldBe true
                fresh.record.idempotencyKey shouldBe "key-v2"
            }
        }
    }
})

private const val SE_COMPACT_PAYLOAD = """{"currency":"EUR","amount":42}"""
private const val SE_OTHER_PAYLOAD = """{"amount":99}"""
private const val SE_NON_JSON_PAYLOAD = "verified sent"
private const val SE_NUL_PAYLOAD = "before\u0000after"
