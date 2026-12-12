package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId

/**
 * Journal stub for plugin tests: the M1 worker stub claims no work, so the
 * plugin never touches the journal — it only requires one to be configured.
 * The real claim protocol arrives with the engine (#1).
 */
internal object NoOpJournal : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null

    // No run headers exist in this fake: the guarded replay start's touch answers
    // "no header" — the safe first-run verdict (design notes, D20; issue #140).
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}
