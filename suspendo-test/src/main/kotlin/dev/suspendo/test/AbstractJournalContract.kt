package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import java.util.UUID

/**
 * The canonical step journal protocol contract (design notes D3) as a shared
 * Kotest base: every backend [Journal] must satisfy these cases. Storage
 * backends subclass it with their journal factory — the testkit
 * `InMemoryJournal`, `PostgresJournal`, `SqliteJournal` — so the protocol
 * stays pinned across implementations instead of drifting per backend.
 *
 * Timer protocol cases (design notes D4) live in [AbstractTimerJournalContract]
 * so step and timer contracts stay cleanly separated.
 *
 * Payload byte-format contract (design notes D13): storage byte-formatting is
 * backend-defined (Postgres `jsonb` normalizes whitespace and key order; SQLite
 * `TEXT` stores verbatim), so completed payload assertions below compare
 * **semantic JSON equality** (parse then compare JSON structures). Byte-exact
 * format assertions belong in backend-specific specs where they add value.
 * The payload contract is any `String?` (D13 amendment, issue #173): the two
 * literal round-trip cases pin that a payload Postgres cannot store as `jsonb`
 * (non-JSON text, text containing U+0000) is still completed losslessly.
 *
 * The factory may return `null` when the backend is unavailable in the current
 * environment (e.g. no Docker daemon for the Postgres specs) — no cases are
 * registered then, matching [AbstractTimerJournalContract],
 * [AbstractStepStatusCountsContract], and [AbstractRunListingContract].
 */
public abstract class AbstractJournalContract(
    newJournal: () -> Journal?,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        fun newRef(step: String): StepRef = StepRef(WorkflowId("wf-${UUID.randomUUID()}"), step)

        test("a step that was never journaled has no outcome") {
            journal.lookup(newRef("charge")).shouldBeNull()
        }

        test("a RUNNING step has no outcome yet") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.lookup(ref).shouldBeNull()
        }

        test("a completed step preserves its JSON payload semantically") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD)
        }

        test("a completed step round-trips its schema hash") {
            // D10 v2 (issue #267): the completion protocol carries the step's
            // schema hash beside the payload — stored, returned, never rewritten
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD, SCHEMA_HASH))
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD, SCHEMA_HASH)
        }

        test("a completion recorded without a schema hash stays NULL (pre-guardrail row)") {
            // a pre-V12/pre-upgrade row never gains a hash: NULL means no schema
            // identity was recorded, and no backend ever writes one in
            val ref = newRef("legacy")
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            val completed = journal.lookup(ref).shouldBeInstanceOf<StepOutcome.Completed>()
            completed.schemaHash.shouldBeNull()
        }

        test("a completed step with a null payload round-trips as null") {
            val ref = newRef("unit")
            journal.complete(ref, StepOutcome.Completed(null))
            journal.lookup(ref) shouldBe StepOutcome.Completed(null)
        }

        test("a completed payload that is not JSON round-trips literally") {
            // D13 amendment (issue #173): the payload contract is any String?,
            // so a body returning plain text must complete, not fail the write
            val ref = newRef("notify")
            journal.complete(ref, StepOutcome.Completed(NON_JSON_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(NON_JSON_PAYLOAD)
        }

        test("a completed payload containing U+0000 round-trips literally") {
            // U+0000 is unrepresentable in Postgres text/json — exact bytes back
            val ref = newRef("split")
            journal.complete(ref, StepOutcome.Completed(NUL_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(NUL_PAYLOAD)
        }

        test("duplicate completion never overwrites the recorded result") {
            // mirrors the transactional unique insert on (workflow_id, step_name)
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            journal.complete(ref, StepOutcome.Completed(DUPLICATE_PAYLOAD))
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD)
        }

        test("a failed step is journaled with retryability") {
            val ref = newRef("notify")
            journal.fail(ref, StepOutcome.Failed("smtp down", retryable = true))
            journal.lookup(ref) shouldBe StepOutcome.Failed("smtp down", retryable = true, attempt = 1)
        }

        test("repeated failed attempts record the latest attempt count and retryability") {
            val ref = newRef("retry-notify")
            journal.fail(ref, StepOutcome.Failed("timeout 1", retryable = true, attempt = 1))
            journal.lookup(ref) shouldBe StepOutcome.Failed("timeout 1", retryable = true, attempt = 1)
            journal.fail(ref, StepOutcome.Failed("timeout 2", retryable = false, attempt = 2))
            journal.lookup(ref) shouldBe StepOutcome.Failed("timeout 2", retryable = false, attempt = 2)
        }

        test("a non-retryable failure keeps its retryability flag") {
            val ref = newRef("notify")
            journal.fail(ref, StepOutcome.Failed(null, retryable = false))
            journal.lookup(ref) shouldBe StepOutcome.Failed(null, retryable = false)
        }

        test("a completed re-attempt supersedes a failed record — failed is not terminal") {
            // retries require it: the next attempt's success replaces the failure
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = true))
            journal.complete(ref, StepOutcome.Completed(RETRY_PAYLOAD))
            journal.lookup(ref).shouldBeCompletedWithJson(RETRY_PAYLOAD)
        }

        test("a failure journaled after a completion leaves the completed payload") {
            // issue #177: a stale worker's late failure must not erase the
            // recorded result — the winner's verdict stands, mirroring the
            // side-effect journal's guarded failSideEffect
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            journal.fail(ref, StepOutcome.Failed("late failure from a stale worker", retryable = true))
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD)
        }

        test("steps are unique per workflow, not globally") {
            val ref = newRef("charge")
            val other = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            journal.lookup(other).shouldBeNull()
            journal.complete(other, StepOutcome.Completed(OTHER_PAYLOAD))
            journal.lookup(other).shouldBeCompletedWithJson(OTHER_PAYLOAD)
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD)
        }

        test("markRunning on a completed step keeps the recorded result") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(COMPACT_PAYLOAD))
            journal.markRunning(ref)
            journal.lookup(ref).shouldBeCompletedWithJson(COMPACT_PAYLOAD)
        }
    }
})

/**
 * Asserts [this] is [StepOutcome.Completed] whose non-null payload parses to
 * the same JSON structure as [expectedJson] (design notes D13) and whose
 * schema hash (design notes, D10 v2) equals [expectedSchemaHash].
 */
internal fun StepOutcome?.shouldBeCompletedWithJson(expectedJson: String, expectedSchemaHash: String) {
    shouldBeCompletedWithJson(expectedJson)
    shouldBeInstanceOf<StepOutcome.Completed>().schemaHash shouldBe expectedSchemaHash
}

/**
 * Asserts [this] is [StepOutcome.Completed] whose non-null payload parses to
 * the same JSON structure as [expectedJson] (design notes D13) — the schema
 * hash (D10 v2) is not asserted: protocol cases store and expect hashes
 * explicitly, engine-driven cases record them.
 */
internal fun StepOutcome?.shouldBeCompletedWithJson(expectedJson: String) {
    val completed = this.shouldBeInstanceOf<StepOutcome.Completed>()
    val actual = completed.payload.shouldNotBeNull()
    Json.parseToJsonElement(actual) shouldBe Json.parseToJsonElement(expectedJson)
}

// Deliberately compact and non-alphabetical key order so normalizing backends
// (such as Postgres jsonb) rewrite the formatting while preserving semantics.
private const val COMPACT_PAYLOAD = """{"currency":"EUR","amount":42}"""
private const val DUPLICATE_PAYLOAD = """{"amount":43}"""
private const val RETRY_PAYLOAD = """{"attempt":2}"""
private const val OTHER_PAYLOAD = """{"amount":7}"""
private const val NON_JSON_PAYLOAD = "sent"
private const val NUL_PAYLOAD = "before\u0000after"

// A literal fingerprint — the protocol stores and returns the hash verbatim;
// what the hash is computed from is the engine's business (D10 v2), pinned by
// the engine-level schema-hash contract.
private const val SCHEMA_HASH = "3f79bb7b435b05321651daefd374cdc681dc06faa65e374e38337b88ca7f2ead"
