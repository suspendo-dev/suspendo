package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable

@Serializable
private data class OrderSnapshot(val orderId: String, val total: Double)

/**
 * Typed step results must survive a journal round-trip: encode → complete →
 * lookup → decode. This is the resume shape after a crash — the step block is
 * never re-run, the recorded payload restores the typed result.
 */
class CodecJournalRoundTripSpec : FunSpec({

    val journal = InMemoryJournal()
    val codec = JsonStepCodec()

    test("a typed result journaled as a payload comes back typed on lookup") {
        val ref = StepRef(WorkflowId("wf-codec"), "load-order")
        val result = OrderSnapshot(orderId = "order-7", total = 99.9)

        journal.markRunning(ref)
        journal.complete(ref, StepOutcome.Completed(codec.encode(result)))

        val recorded = journal.lookup(ref) as StepOutcome.Completed
        codec.decode<OrderSnapshot>(requireNotNull(recorded.payload)) shouldBe result
    }

    test("a step completed without a result restores as a payloadless completion") {
        val ref = StepRef(WorkflowId("wf-codec"), "audit")

        journal.complete(ref, StepOutcome.Completed(codec.encode<String>(null)))

        val recorded = journal.lookup(ref) as StepOutcome.Completed
        recorded.payload shouldBe null
    }

    test("a corrupted payload surfaces as PayloadDecodeException, not a raw parse error") {
        // distinct step: a recorded payload that later drifted from the result schema
        val ref = StepRef(WorkflowId("wf-codec"), "corrupted-step")

        journal.complete(ref, StepOutcome.Completed("{corrupted"))

        val recorded = journal.lookup(ref) as StepOutcome.Completed
        shouldThrow<PayloadDecodeException> {
            codec.decode<OrderSnapshot>(requireNotNull(recorded.payload))
        }
    }
})
