package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] shipped with the testkit — the transactional
 * unique-insert analogue of the Postgres contract (design notes D3):
 * [complete] never overwrites an already-recorded outcome, [fail] records
 * the latest attempt.
 *
 * Deliberately self-contained: the `dev.suspendo.core.InMemoryJournal` lives
 * in suspendo-core's *test* sourceset and is not published, so the testkit
 * carries its own copy until core promotes a shared one.
 */
public class InMemoryJournal : Journal {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // RUNNING is lease state (design notes D5); nothing durable to record in-memory
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        // Completed is terminal (never overwritten); a Failed or absent record
        // is superseded by the next attempt's completion — mirrors the engine
        // semantics (see suspendo-core InMemoryJournal) so retries can succeed.
        entries.compute(ref) { _, existing ->
            when (existing) {
                is StepOutcome.Completed -> existing
                else -> outcome
            }
        }
    }

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        entries[ref] = outcome
    }
}
