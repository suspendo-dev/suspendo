package dev.suspendo.test

/**
 * The run-start vs prune contract ([AbstractRunStartVsPruneContract], D20 /
 * issue #140) against the testkit [InMemoryJournal]: the cutoff and every touch
 * are judged by the journal's injected [VirtualClock], and aging happens on the
 * stored header write instants through the journal's own clock. The current
 * journal is parked in a companion holder because the constructor lambdas run
 * while the spec instance is still initializing.
 */
class InMemoryJournalRunStartVsPruneContractSpec : AbstractRunStartVsPruneContract(
    newJournal = { InMemoryJournal(VirtualClock()).also { current.latest = it } },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {
    private companion object {
        val current = CurrentRunStartJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentRunStartJournal {
    var latest: InMemoryJournal? = null
}
