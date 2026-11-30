package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef

/**
 * Journal stub for plugin tests: the M1 worker stub claims no work, so the
 * plugin never touches the journal — it only requires one to be configured.
 * The real claim protocol arrives with the engine (#1).
 */
internal object NoOpJournal : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null

    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}
