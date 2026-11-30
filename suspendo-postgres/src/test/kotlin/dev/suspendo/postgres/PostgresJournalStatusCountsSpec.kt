package dev.suspendo.postgres

import dev.suspendo.test.AbstractStepStatusCountsContract

/**
 * The optional status-counts capability contract (issue #20) against a real
 * Postgres (Testcontainers; requires a Docker daemon — see the module README).
 * The factory resets the shared table per case so counts are asserted against
 * a known-empty store.
 */
class PostgresJournalStatusCountsSpec : AbstractStepStatusCountsContract<PostgresJournal>({
    if (TestPostgres.available) {
        TestPostgres.truncate()
        PostgresJournal(TestPostgres.dataSource)
    } else {
        null
    }
})
