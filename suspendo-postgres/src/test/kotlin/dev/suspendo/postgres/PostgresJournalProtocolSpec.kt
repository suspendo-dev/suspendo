package dev.suspendo.postgres

/**
 * The journal protocol contract against a real Postgres (Testcontainers;
 * requires a Docker daemon — see the module README).
 */
class PostgresJournalProtocolSpec : JournalContractSpec({ PostgresJournal(TestPostgres.dataSource) })
