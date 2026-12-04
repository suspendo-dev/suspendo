package dev.suspendo.test

/**
 * Shared [AbstractRetentionJournalContract] (D20) against the testkit
 * [InMemoryJournal]: the cutoff is judged by the journal's injected
 * [VirtualClock] (the embedded-backend divergence — no database clock), and
 * aging happens on the stored header write instants through the journal's own
 * clock. The current journal is parked in a companion holder because the
 * constructor lambdas run while the spec instance is still initializing.
 */
class InMemoryRetentionJournalContractSpec : AbstractRetentionJournalContract(
    newJournal = { InMemoryJournal(VirtualClock()).also { current.latest = it } },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {
    private companion object {
        val current = CurrentRetentionJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentRetentionJournal {
    var latest: InMemoryJournal? = null
}
