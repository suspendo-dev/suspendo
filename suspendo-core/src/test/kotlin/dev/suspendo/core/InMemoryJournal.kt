package dev.suspendo.core

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] mirroring the Postgres contract (M1 dev/test backend).
 * `complete` mirrors the transactional unique insert analogue: an existing
 * [StepOutcome.Completed] is terminal and never overwritten; anything else
 * (absent or a non-terminal [StepOutcome.Failed]) is superseded by the next
 * attempt landing, so a step that failed and later succeeded on replay stays
 * completed.
 */
public class InMemoryJournal : Journal {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // nothing durable to record in-memory; RUNNING state is lease-driven
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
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
