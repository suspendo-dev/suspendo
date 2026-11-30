package dev.suspendo.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class JournalProtocolSpec : FunSpec({

    val journal = InMemoryJournal()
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

    test("a completed re-attempt supersedes a failed record — failed is not terminal") {
        journal.fail(ref, StepOutcome.Failed("gateway down", retryable = false))
        journal.complete(ref, StepOutcome.Completed("attempt-2"))
        journal.lookup(ref) shouldBe StepOutcome.Completed("attempt-2")
    }

    test("a failed step is journaled with retryability") {
        val failRef = StepRef(WorkflowId("wf-1"), "notify")
        journal.fail(failRef, StepOutcome.Failed("smtp down", retryable = true))
        journal.lookup(failRef) shouldBe StepOutcome.Failed("smtp down", retryable = true)
    }

    test("steps are unique per workflow, not globally") {
        val other = StepRef(WorkflowId("wf-2"), "charge")
        journal.lookup(other) shouldBe null
    }
})
