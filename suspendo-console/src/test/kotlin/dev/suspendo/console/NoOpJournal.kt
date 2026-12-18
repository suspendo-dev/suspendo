package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId

/**
 * Journal stub for the console specs: implements no optional capability (no
 * `RunListing`, no `RunQuery`) — it drives the install fail-fast and the
 * capability-missing notice. The capable journal in these specs is the
 * testkit [InMemoryJournal].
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
