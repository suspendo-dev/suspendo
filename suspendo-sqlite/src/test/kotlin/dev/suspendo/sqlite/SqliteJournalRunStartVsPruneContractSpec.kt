package dev.suspendo.sqlite

import dev.suspendo.core.Journal
import dev.suspendo.test.AbstractRunStartVsPruneContract
import dev.suspendo.test.VirtualClock
import java.time.Instant

/**
 * The run-start vs prune contract ([AbstractRunStartVsPruneContract], D20 /
 * issue #140) against [SqliteJournal]: the cutoff and every touch are judged by
 * the journal's injected [VirtualClock] (the embedded divergence — SQLite has
 * no database clock), and aging rewrites the stored header write instants
 * through the journal's own connection. The current journal is parked in a
 * companion holder because the constructor lambdas run while the spec instance
 * is still initializing (same shape as the retention contract wiring).
 */
class SqliteJournalRunStartVsPruneContractSpec : AbstractRunStartVsPruneContract(
    newJournal = {
        SqliteJournal("jdbc:sqlite::memory:", clock = clock).also { current.latest = it }
    },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {
    private companion object {
        val clock = VirtualClock(Instant.parse("2026-12-05T08:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        val current = CurrentRunStartJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentRunStartJournal {
    var latest: SqliteJournal? = null
}
