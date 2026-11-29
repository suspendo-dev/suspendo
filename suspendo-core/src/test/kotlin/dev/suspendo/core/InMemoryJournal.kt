package dev.suspendo.core

import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] mirroring the Postgres contract (M1 dev/test backend).
 * `complete` uses putIfAbsent: the transactional unique insert analogue, so
 * duplicate completion never overwrites a recorded result.
 */
public class InMemoryJournal : Journal {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // nothing durable to record in-memory; RUNNING state is lease-driven
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        entries.putIfAbsent(ref, outcome)
    }

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        entries[ref] = outcome
    }
}
