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
 * mirroring the InMemoryJournal spec in suspendo-core, including its final
 * completion rule: an existing Completed record is terminal, while a Failed
 * record is superseded by the next attempt's completion (failed re-executes
 * on replay).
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

        test("a completed re-attempt supersedes a failed record — failed is not terminal") {
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = false))
            journal.complete(ref, StepOutcome.Completed(RETRY_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(RETRY_PAYLOAD)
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
    }
})

private const val CANONICAL_PAYLOAD = """{"amount": 42}"""
private const val DUPLICATE_PAYLOAD = """{"amount": 43}"""
private const val RETRY_PAYLOAD = """{"attempt": 2}"""
private const val OTHER_PAYLOAD = """{"amount": 7}"""
