package dev.suspendo.postgres

import dev.suspendo.test.AbstractQueuePauseContract

/**
 * Verifies [PostgresJournal] against [AbstractQueuePauseContract] (issue #291) on real
 * Postgres (Testcontainers). [renewJournal] opens a fresh journal instance over the
 * same database — a process restart's shape — so the pause-survives-restart case runs.
 * The journal judges clock windows with Postgres `now()` (issue #186), so `advanceTime`
 * ages the queue rows on the database side.
 */
class PostgresQueuePauseContractSpec : AbstractQueuePauseContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    advanceTime = { TestPostgres.ageQueueClocks(it) },
    renewJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
)
