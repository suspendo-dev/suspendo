package dev.suspendo.postgres

import dev.suspendo.test.AbstractEventJournalContract

/**
 * Shared [AbstractEventJournalContract] (D21) against real Postgres (Testcontainers,
 * initialized with the real V1–V9 DDL resources); the storage-level row-count seam
 * reads `suspendo_workflow_events` straight from the table.
 */
class PostgresJournalEventContractSpec : AbstractEventJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    countEventRows = { _, workflowId, eventName ->
        if (TestPostgres.available) TestPostgres.eventRowCount(workflowId, eventName) else null
    },
)
