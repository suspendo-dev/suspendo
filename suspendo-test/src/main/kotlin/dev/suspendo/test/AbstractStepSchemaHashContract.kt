package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepCodec
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.KSerializer
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The engine-level schema-hash contract (design notes, D10 v2; issue #267) as
 * a shared Kotest base: the real [Suspendo.workflow] engine records the
 * per-step schema hash with every `COMPLETED` step — typed and raw — over any
 * backend [Journal]. Storage backends subclass it with their journal factory
 * (testkit `InMemoryJournal`, `PostgresJournal`, `SqliteJournal`) so the
 * recording behavior stays pinned across implementations.
 *
 * The hash is of the **decoded shape**, never the stored bytes: the contract
 * pins determinism across invocations, `version`-bump sensitivity, typed-vs-raw
 * distinctness, and — by driving the same step shape through a plain-text codec
 * and the default JSON codec — that the wire format the journal stores never
 * participates (on Postgres the plain-text payload is stored as the D13
 * raw-payload wrapper, on TEXT/verbatim backends it is stored verbatim; the
 * recorded hash is identical in both worlds).
 *
 * The legacy-NULL row case (pre-guardrail completions carry no hash) lives in
 * [AbstractJournalContract] at the protocol level and in the backends'
 * migration specs at the storage level.
 *
 * The factory may return `null` when the backend is unavailable in the current
 * environment (e.g. no Docker daemon for the Postgres specs) — no cases are
 * registered then, matching [AbstractJournalContract].
 */
public abstract class AbstractStepSchemaHashContract(
    newJournal: () -> Journal?,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {

        test("typed and raw steps record a schema hash on completion") {
            val typedWorkflow = WorkflowId("wf-hash-typed-${UUID.randomUUID()}")
            val rawWorkflow = WorkflowId("wf-hash-raw-${UUID.randomUUID()}")
            Suspendo.workflow(typedWorkflow, journal) {
                step<String>("result") { "typed value" }
            }
            Suspendo.workflow(rawWorkflow, journal) {
                step("result") { "raw value" }
            }
            journal
                .lookup(StepRef(typedWorkflow, "result"))
                .shouldBeInstanceOf<StepOutcome.Completed>()
                .schemaHash.shouldNotBeNull()
            journal
                .lookup(StepRef(rawWorkflow, "result"))
                .shouldBeInstanceOf<StepOutcome.Completed>()
                .schemaHash.shouldNotBeNull()
        }

        test("the hash is deterministic across invocations of the same shape") {
            val first = WorkflowId("wf-hash-det-a-${UUID.randomUUID()}")
            val second = WorkflowId("wf-hash-det-b-${UUID.randomUUID()}")
            Suspendo.workflow(first, journal) {
                step<String>("result") { "same" }
            }
            Suspendo.workflow(second, journal) {
                step<String>("result") { "same" }
            }
            val a = journal.lookup(StepRef(first, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            val b = journal.lookup(StepRef(second, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            a.schemaHash shouldBe b.schemaHash
        }

        test("a version bump changes the hash for the same shape") {
            val first = WorkflowId("wf-hash-v1-${UUID.randomUUID()}")
            val second = WorkflowId("wf-hash-v2-${UUID.randomUUID()}")
            Suspendo.workflow(first, journal) {
                step<String>("result") { "same" }
            }
            Suspendo.workflow(second, journal) {
                step<String>("result", version = 2) { "same" }
            }
            val v1 = journal.lookup(StepRef(first, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            val v2 = journal.lookup(StepRef(second, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            v1.schemaHash shouldNotBe v2.schemaHash
        }

        test("a D13-wrapped and an unwrapped payload of the same shape hash identically") {
            // same step name, same version, same String shape — the only
            // difference is the codec's wire format: the plain-text payload is
            // not JSON, so the Postgres journal stores it as the D13 lossless
            // raw-payload wrapper while the JSON payload stores unwrapped;
            // the recorded hash is of the decoded shape and never differs
            val plainWorkflow = WorkflowId("wf-hash-plain-${UUID.randomUUID()}")
            val jsonWorkflow = WorkflowId("wf-hash-json-${UUID.randomUUID()}")
            Suspendo.workflow(plainWorkflow, journal) {
                step<String>("result", codec = PlainTextStepCodec) { "not json at all" }
            }
            Suspendo.workflow(jsonWorkflow, journal) {
                step<String>("result") { "not json at all" }
            }
            val plain = journal.lookup(StepRef(plainWorkflow, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            val json = journal.lookup(StepRef(jsonWorkflow, "result")).shouldBeInstanceOf<StepOutcome.Completed>()
            plain.payload shouldBe "not json at all"
            json.payload shouldBe "\"not json at all\""
            plain.schemaHash shouldBe json.schemaHash
        }

        test("a replay keeps the recorded hash and skips the block") {
            val workflow = WorkflowId("wf-hash-replay-${UUID.randomUUID()}")
            val executions = AtomicInteger(0)
            val first = Suspendo.workflow(workflow, journal) {
                step<String>("result") {
                    executions.incrementAndGet()
                    "recorded"
                }
            }
            val second = Suspendo.workflow(workflow, journal) {
                step<String>("result") {
                    executions.incrementAndGet()
                    "rewritten"
                }
            }
            executions.get() shouldBe 1
            second shouldBe first
            journal
                .lookup(StepRef(workflow, "result"))
                .shouldBeInstanceOf<StepOutcome.Completed>()
                .schemaHash.shouldNotBeNull()
        }
    }
})

/**
 * A codec whose wire format is the value's plain text — not JSON. Only the
 * `String` shape is supported: `decode` hands the stored payload back, which
 * is exact for the round trip this contract drives.
 */
private object PlainTextStepCodec : StepCodec {
    override fun <T> encode(result: T?, serializer: KSerializer<T>): String? = result?.toString()

    @Suppress("UNCHECKED_CAST")
    override fun <T> decode(payload: String, serializer: KSerializer<T>): T = payload as T
}
