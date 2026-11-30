package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * The canonical journal protocol contract (design notes D3) as a shared
 * Kotest base: every backend [Journal] must satisfy these cases. Storage
 * backends subclass it with their journal factory — `PostgresJournal`
 * (issue #5), SQLite and friends — so the protocol stays pinned across
 * implementations instead of drifting per backend.
 */
public abstract class AbstractJournalContract(
    newJournal: () -> Journal,
) : FunSpec({

    val journal = newJournal()
    val ref = StepRef(WorkflowId("wf-1"), "charge")

    test("a step that was never journaled has no outcome") {
        journal.lookup(ref) shouldBe null
    }

    test("a completed step is returned exactly as recorded") {
        journal.markRunning(ref)
        journal.complete(ref, StepOutcome.Completed("""{"amount":42}"""))
        journal.lookup(ref) shouldBe StepOutcome.Completed("""{"amount":42}""")
    }

    test("duplicate completion never overwrites the recorded result") {
        // mirrors the transactional unique insert on (workflow_id, step_name)
        journal.complete(ref, StepOutcome.Completed("duplicate"))
        journal.lookup(ref) shouldBe StepOutcome.Completed("""{"amount":42}""")
    }

    test("a failed step is journaled with retryability") {
        val failRef = StepRef(WorkflowId("wf-1"), "notify")
        journal.fail(failRef, StepOutcome.Failed("smtp down", retryable = true))
        journal.lookup(failRef) shouldBe StepOutcome.Failed("smtp down", retryable = true)
    }

    test("a completed re-attempt supersedes a failed record — failed is not terminal") {
        // retries require it: the next attempt's success replaces the failure
        val failRef = StepRef(WorkflowId("wf-2"), "charge")
        journal.fail(failRef, StepOutcome.Failed("gateway down", retryable = true))
        journal.complete(failRef, StepOutcome.Completed("attempt-2"))
        journal.lookup(failRef) shouldBe StepOutcome.Completed("attempt-2")
    }

    test("steps are unique per workflow, not globally") {
        val other = StepRef(WorkflowId("wf-3"), "charge")
        journal.lookup(other) shouldBe null
    }
})
