package dev.suspendo.postgres

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * The journal protocol contract (issue #5) every backend must satisfy,
 * mirroring the InMemoryJournal spec in suspendo-core.
 *
 * Kept local to suspendo-postgres for now: issue #8 will publish the shared
 * contract spec in suspendo-test, and a follow-up replaces this base with it.
 *
 * Two Postgres-specific adaptations baked into the cases:
 * - payloads are `jsonb`, so every completed payload below is valid JSON
 *   written in jsonb-canonical form (round-trips stay byte-stable);
 * - workflow ids are unique per run, so the persistent table never leaks rows
 *   between runs.
 */
public abstract class JournalContractSpec(
    createJournal: () -> Journal,
) : FunSpec({
    val journal = if (TestPostgres.available) createJournal() else null

    if (journal != null) {
        fun newRef(step: String): StepRef = StepRef(WorkflowId("wf-" + UUID.randomUUID()), step)

        test("a step that was never journaled has no outcome") {
            journal.lookup(newRef("charge")).shouldBeNull()
        }

        test("a RUNNING step has no outcome yet") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.lookup(ref).shouldBeNull()
        }

        test("a completed step is returned exactly as recorded") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(CANONICAL_PAYLOAD)
        }

        test("duplicate completion never overwrites the recorded result") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            journal.complete(ref, StepOutcome.Completed(DUPLICATE_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(CANONICAL_PAYLOAD)
        }

        test("completion cannot overwrite a recorded failure") {
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("smtp down", retryable = true))
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Failed("smtp down", retryable = true)
        }

        test("a failed step is journaled with retryability") {
            val ref = newRef("notify")
            journal.fail(ref, StepOutcome.Failed("smtp down", retryable = true))
            journal.lookup(ref) shouldBe StepOutcome.Failed("smtp down", retryable = true)
        }

        test("a non-retryable failure keeps its retryability flag") {
            val ref = newRef("notify")
            journal.fail(ref, StepOutcome.Failed(null, retryable = false))
            journal.lookup(ref) shouldBe StepOutcome.Failed(null, retryable = false)
        }

        test("steps are unique per workflow, not globally") {
            val ref = newRef("charge")
            val otherWorkflow = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            journal.lookup(otherWorkflow).shouldBeNull()
            journal.complete(otherWorkflow, StepOutcome.Completed(OTHER_PAYLOAD))
            journal.lookup(otherWorkflow) shouldBe StepOutcome.Completed(OTHER_PAYLOAD)
            journal.lookup(ref) shouldBe StepOutcome.Completed(CANONICAL_PAYLOAD)
        }

        test("markRunning on a completed step keeps the recorded result") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            journal.markRunning(ref)
            journal.lookup(ref) shouldBe StepOutcome.Completed(CANONICAL_PAYLOAD)
        }

        test("markRunning on a failed step keeps the recorded outcome") {
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("boom", retryable = false))
            journal.markRunning(ref)
            journal.lookup(ref) shouldBe StepOutcome.Failed("boom", retryable = false)
        }
    }
})

private const val CANONICAL_PAYLOAD = """{"amount": 42}"""
private const val DUPLICATE_PAYLOAD = """{"amount": 43}"""
private const val OTHER_PAYLOAD = """{"amount": 7}"""
