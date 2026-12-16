package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import java.util.concurrent.atomic.AtomicInteger

@Serializable
private data class Receipt(val id: String, val total: Int)

/** A codec whose wire format is plain text — the payload the journal stores is not JSON. */
private object PlainTextStepCodec : StepCodec {
    override fun <T> encode(result: T?, serializer: KSerializer<T>): String? = result?.toString()
    @Suppress("UNCHECKED_CAST")
    override fun <T> decode(payload: String, serializer: KSerializer<T>): T = payload as T
}

/**
 * Engine-level recording of the per-step schema hash (design notes, D10 v2;
 * issue #267): the shared completion path writes the hash with every
 * `COMPLETED` step — descriptor tree for typed steps, the `raw` token for raw
 * steps — and the hash is of the decoded shape, never the stored bytes.
 * Cross-backend pinning lives in the shared `AbstractStepSchemaHashContract`
 * (suspendo-test); this spec covers the core path on the testkit journal.
 */
class StepSchemaHashRecordingSpec : FunSpec({

    test("a raw step records its schema hash on completion") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hash-raw")
        Suspendo.workflow(wf, journal) {
            step("ship") { "dispatched" }
        }
        val recorded = journal.lookup(StepRef(wf, "ship")).shouldBeInstanceOf<StepOutcome.Completed>()
        recorded.payload shouldBe "dispatched"
        recorded.schemaHash shouldBe StepSchemaHash.ofRaw("ship", 1)
    }

    test("a typed step records its descriptor hash through the reified overload") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hash-typed")
        val result = Suspendo.workflow(wf, journal) {
            step<Receipt>("receipt") { Receipt("r-1", 42) }
        }
        result shouldBe Receipt("r-1", 42)
        val recorded = journal.lookup(StepRef(wf, "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        recorded.schemaHash shouldBe StepSchemaHash.ofDescriptor("receipt", 1, Receipt.serializer().descriptor)
    }

    test("a typed step records its descriptor hash through the explicit-serializer overload") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hash-explicit")
        Suspendo.workflow(wf, journal) {
            step("receipt", Receipt.serializer(), version = 3) { Receipt("r-2", 7) }
        }
        val recorded = journal.lookup(StepRef(wf, "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        recorded.schemaHash shouldBe StepSchemaHash.ofDescriptor("receipt", 3, Receipt.serializer().descriptor)
    }

    test("a version bump changes the recorded hash") {
        val journal = InMemoryJournal()
        Suspendo.workflow(WorkflowId("wf-hash-v1"), journal) {
            step<Receipt>("receipt") { Receipt("a", 1) }
        }
        Suspendo.workflow(WorkflowId("wf-hash-v2"), journal) {
            step<Receipt>("receipt", version = 2) { Receipt("a", 1) }
        }
        val v1 = journal.lookup(StepRef(WorkflowId("wf-hash-v1"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        val v2 = journal.lookup(StepRef(WorkflowId("wf-hash-v2"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        v1.schemaHash shouldNotBe v2.schemaHash
    }

    test("a replay keeps the recorded hash and skips the block") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hash-replay")
        val executions = AtomicInteger(0)
        val first = Suspendo.workflow(wf, journal) {
            step<Receipt>("receipt") { executions.incrementAndGet(); Receipt("r-3", 9) }
        }
        val second = Suspendo.workflow(wf, journal) {
            step<Receipt>("receipt") { executions.incrementAndGet(); Receipt("other", 0) }
        }
        executions.get() shouldBe 1
        first shouldBe second
        val replayed = journal.lookup(StepRef(wf, "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        replayed.schemaHash shouldBe StepSchemaHash.ofDescriptor("receipt", 1, Receipt.serializer().descriptor)
    }

    test("the codec's wire format never participates — same shape, same hash") {
        // the D13 invariance at the engine level: a codec storing the payload as
        // plain text (Postgres wraps it as the D13 raw-payload envelope) and the
        // default JSON codec hash identically — the hash is of the decoded shape
        val journal = InMemoryJournal()
        Suspendo.workflow(WorkflowId("wf-hash-plain"), journal) {
            step<String>("receipt", codec = PlainTextStepCodec) { "plain text" }
        }
        Suspendo.workflow(WorkflowId("wf-hash-json"), journal) {
            step<String>("receipt") { "plain text" }
        }
        val plain = journal.lookup(StepRef(WorkflowId("wf-hash-plain"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        val json = journal.lookup(StepRef(WorkflowId("wf-hash-json"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        plain.payload shouldNotBe json.payload // stored wire formats genuinely differ
        plain.schemaHash shouldBe json.schemaHash
    }

    test("typed and raw steps of one shape hash differently") {
        val journal = InMemoryJournal()
        Suspendo.workflow(WorkflowId("wf-hash-raw2"), journal) {
            step("receipt") { "plain text" }
        }
        Suspendo.workflow(WorkflowId("wf-hash-typed2"), journal) {
            step<String>("receipt") { "plain text" }
        }
        val raw = journal.lookup(StepRef(WorkflowId("wf-hash-raw2"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        val typed = journal.lookup(StepRef(WorkflowId("wf-hash-typed2"), "receipt")).shouldBeInstanceOf<StepOutcome.Completed>()
        raw.schemaHash shouldNotBe typed.schemaHash
    }

    test("a failed step records no schema hash") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hash-failed")
        try {
            Suspendo.workflow(wf, journal) {
                step("boom") { error("no delivery") }
            }
        } catch (ignored: IllegalStateException) {
            // a single-attempt step rethrows the block's failure unchanged
        }
        journal.lookup(StepRef(wf, "boom")).shouldBeInstanceOf<StepOutcome.Failed>()
    }
})
