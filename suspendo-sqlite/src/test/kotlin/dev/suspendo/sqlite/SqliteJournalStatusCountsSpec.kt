package dev.suspendo.sqlite

import dev.suspendo.test.AbstractStepStatusCountsContract

/**
 * The status-counts capability contract (issue #20). The factory hands out a
 * fresh in-memory database per case, so counts are asserted against a
 * known-empty store — no truncation needed, because a per-connection
 * `:memory:` database vanishes with its connection.
 */
class SqliteJournalStatusCountsSpec : AbstractStepStatusCountsContract<SqliteJournal>({
    SqliteJournal("jdbc:sqlite::memory:")
})
