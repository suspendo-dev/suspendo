package dev.suspendo.sqlite

import dev.suspendo.test.AbstractRunFenceContract
import dev.suspendo.test.VirtualClock

/**
 * The run-fence contract ([AbstractRunFenceContract], issue #223) against
 * [SqliteJournal]: the fence moves through the journal's own connection via
 * the `bumpWorkflowFences` seam — SQLite carries no
 * [dev.suspendo.core.AdminWriteOps] capability (the documented lease-less
 * posture), so the seam stands in for one admin write's bump and the contract
 * pins the engine-side anchor-and-compare that fences a stale writer off.
 * Every header write is judged by the journal's injected virtual clock, the
 * embedded divergence.
 */
class SqliteJournalRunFenceContractSpec : AbstractRunFenceContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock) },
    moveFence = { j, wf -> (j as SqliteJournal).bumpWorkflowFences(listOf(wf)) },
    reopenRun = { j, wf -> (j as SqliteJournal).bumpWorkflowFences(listOf(wf)) },
) {
    private companion object {
        val clock = VirtualClock(java.time.Instant.parse("2026-12-12T08:00:00Z"))
    }
}
