package dev.suspendo.test

/**
 * The run-fence contract ([AbstractRunFenceContract], issue #223) against the
 * testkit [InMemoryJournal]: the fence moves through the `bumpWorkflowFences`
 * seam — the journal carries no [dev.suspendo.core.AdminWriteOps] capability
 * (the documented lease-less posture), so the seam stands in for one admin
 * write's bump and the contract pins the engine-side anchor-and-compare that
 * fences a stale writer off. The virtual clock drives every header instant.
 */
class InMemoryJournalRunFenceContractSpec : AbstractRunFenceContract(
    newJournal = { InMemoryJournal(VirtualClock()) },
    moveFence = { j, wf -> (j as InMemoryJournal).bumpWorkflowFences(listOf(wf)) },
    reopenRun = { j, wf -> (j as InMemoryJournal).bumpWorkflowFences(listOf(wf)) },
)
