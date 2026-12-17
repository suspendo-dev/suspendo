package dev.suspendo.test

import dev.suspendo.core.WorkflowId

/**
 * Runs [AbstractUpdateWithStartContract] (D24) against the testkit's [InMemoryJournal]:
 * the cutoff and every header write are judged by the journal's injected [VirtualClock]
 * (the embedded divergence — the in-memory journal has no database clock), and aging
 * rewrites the stored header write instants through the journal's own seam.
 */
class InMemoryJournalUpdateWithStartContractSpec : AbstractUpdateWithStartContract(
    newJournal = {
        InMemoryJournal(VirtualClock()).also { current.latest = it }
    },
    markTerminal = { journal, workflowId, completed ->
        val mem = journal as InMemoryJournal
        if (completed) mem.markWorkflowCompleted(workflowId) else mem.markWorkflowFailed(workflowId)
    },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {
    private companion object {
        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        val current = CurrentUpdateWithStartJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentUpdateWithStartJournal {
    var latest: InMemoryJournal? = null
}
