package dev.suspendo.postgres

import dev.suspendo.test.AbstractStepSchemaHashContract

/** The engine-level schema-hash contract (D10 v2) on the Postgres journal. */
class PostgresJournalSchemaHashContractSpec : AbstractStepSchemaHashContract({
    if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null
})
