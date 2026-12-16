package dev.suspendo.sqlite

import dev.suspendo.test.AbstractStepSchemaHashContract

/** The engine-level schema-hash contract (D10 v2) on the SQLite journal. */
class SqliteJournalSchemaHashContractSpec : AbstractStepSchemaHashContract({ SqliteJournal("jdbc:sqlite::memory:") })
