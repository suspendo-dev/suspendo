package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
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

    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}
