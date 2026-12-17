package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.serializer

/**
 * Unit tests for [Suspendo.queryRun] / [Suspendo.readStepResult] (design
 * notes, D24; issue #277): the fail-fast posture on journals without the
 * [RunQuery] capability, the capability-free step-result read, and argument
 * validation. The snapshot semantics themselves are pinned per backend by the
 * shared `AbstractRunQueryContract` in suspendo-test.
 */
class SuspendoRunQuerySpec : FunSpec({

    test("queryRun fails fast on a journal without the RunQuery capability") {
        shouldThrow<UnsupportedOperationException> {
            Suspendo.queryRun(BareJournal(), WorkflowId("wf"))
        }
    }

    test("readStepResult needs no optional capability — one primary-key lookup on any Journal") {
        val wf = WorkflowId("wf")
        Suspendo.readStepResult<Int>(BareJournal(StepOutcome.Completed("42")), wf, "charge") shouldBe 42
        Suspendo.readStepResult(BareJournal(StepOutcome.Completed("42")), wf, "charge", serializer<Int>()) shouldBe 42
        Suspendo.readStepResult<Int?>(BareJournal(StepOutcome.Completed(null)), wf, "bare") shouldBe null
        shouldThrow<PayloadDecodeException> {
            Suspendo.readStepResult<Int>(BareJournal(StepOutcome.Completed(null)), wf, "bare")
        }
        Suspendo.readStepResult<Int>(BareJournal(StepOutcome.Failed("x", retryable = true)), wf, "boom").shouldBeNull()
        Suspendo.readStepResult<Int>(BareJournal(null), wf, "absent").shouldBeNull()
    }

    test("readStepResult refuses a blank stepName") {
        shouldThrow<IllegalArgumentException> {
            Suspendo.readStepResult<Int>(BareJournal(null), WorkflowId("wf"), " ")
        }
    }
})

/** A protocol-only journal: every optional capability absent, one canned lookup outcome. */
private class BareJournal(private val outcome: StepOutcome? = null) : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = outcome
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}
