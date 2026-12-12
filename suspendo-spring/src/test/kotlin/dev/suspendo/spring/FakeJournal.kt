package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import java.util.concurrent.atomic.AtomicInteger

/**
 * Module-local in-memory journal for the Spring specs. Deliberately not the
 * suspendo-test testkit — this module carries its own minimal fake so its
 * tests stay self-contained (the workers idle-poll and never touch the
 * journal until the claim protocol lands).
 */
internal open class FakeJournal : Journal {

    /** Number of step lookups served; lets specs observe that nothing polls the journal yet. */
    val lookups = AtomicInteger()

    override suspend fun lookup(ref: StepRef): StepOutcome? {
        lookups.incrementAndGet()
        return null
    }

    // No run headers exist in this fake: the guarded replay start's touch answers
    // "no header" — the safe first-run verdict (design notes, D20; issue #140).
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}
