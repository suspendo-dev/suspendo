package dev.suspendo.postgres

import dev.suspendo.test.AbstractQueueControlsContract

/** Verifies [PostgresJournal] against [AbstractQueueControlsContract] (D22) on real Postgres. */
class PostgresQueueControlsContractSpec : AbstractQueueControlsContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
)
