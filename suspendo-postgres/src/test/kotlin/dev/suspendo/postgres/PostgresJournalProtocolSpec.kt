package dev.suspendo.postgres

import dev.suspendo.test.AbstractJournalContract

/**
 * The canonical step journal protocol contract ([AbstractJournalContract] in
 * suspendo-test, design notes D3/D13) against a real Postgres (Testcontainers;
 * requires a Docker daemon — see the module README).
 */
class PostgresJournalProtocolSpec : AbstractJournalContract({
    if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null
})
