package dev.suspendo.sqlite

import dev.suspendo.test.AbstractUpdateWithStartContract
import dev.suspendo.test.VirtualClock
import java.time.Instant

/**
 * The update-with-start contract ([AbstractUpdateWithStartContract], D24 part 2) against
 * [SqliteJournal]: every `sendUpdateWithStart` decision serializes on the journal's
 * `BEGIN IMMEDIATE` write lock (the single-writer analogue of the SQL transaction), the
 * cutoff and every header write are judged by the journal's injected [VirtualClock] (the
 * embedded divergence — SQLite has no database clock), and aging rewrites the stored
 * header write instants through the journal's own seam. The current journal is parked in
 * a companion holder because the constructor lambdas run while the spec instance is
 * still initializing (same shape as the retention contract wiring).
 */
class SqliteJournalUpdateWithStartContractSpec : AbstractUpdateWithStartContract(
    newJournal = {
        SqliteJournal("jdbc:sqlite::memory:", clock = clock).also { current.latest = it }
    },
    markTerminal = { journal, workflowId, completed ->
        val sqlite = journal as SqliteJournal
        if (completed) sqlite.markWorkflowCompleted(workflowId) else sqlite.markWorkflowFailed(workflowId)
    },
    ageHeaders = { ids, olderThan -> checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) },
) {
    private companion object {
        val clock = VirtualClock(Instant.parse("2026-12-05T08:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        val current = CurrentUpdateWithStartJournal()
    }
}

/** Holds the journal the last [newJournal] call produced for the aging seam. */
private class CurrentUpdateWithStartJournal {
    var latest: SqliteJournal? = null
}
