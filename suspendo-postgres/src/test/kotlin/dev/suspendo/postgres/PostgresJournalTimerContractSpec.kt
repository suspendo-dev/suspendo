package dev.suspendo.postgres

import dev.suspendo.test.AbstractTimerJournalContract

/**
 * The canonical timer protocol contract ([AbstractTimerJournalContract] in
 * suspendo-test, design notes D4) against a real Postgres (Testcontainers;
 * requires a Docker daemon — without one no tests register and the build stays
 * green, matching every spec in this module).
 */
class PostgresJournalTimerContractSpec : AbstractTimerJournalContract({
    if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null
})
