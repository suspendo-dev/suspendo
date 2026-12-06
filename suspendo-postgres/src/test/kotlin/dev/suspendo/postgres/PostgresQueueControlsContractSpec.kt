package dev.suspendo.postgres

import dev.suspendo.test.AbstractQueueControlsContract

/**
 * Verifies [PostgresJournal] against [AbstractQueueControlsContract] (D22) on real Postgres.
 *
 * The dispatch-rate trailing window and lease adoptions are judged with Postgres
 * `now()` (issue #186), so `advanceTime` ages the queue rows on the database side
 * instead of sleeping — the clock-window tests stay deterministic on slow runners.
 */
class PostgresQueueControlsContractSpec : AbstractQueueControlsContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    advanceTime = { TestPostgres.ageQueueClocks(it) },
)
