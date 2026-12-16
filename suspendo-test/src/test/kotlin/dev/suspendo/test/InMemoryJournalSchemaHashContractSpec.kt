package dev.suspendo.test

/** The engine-level schema-hash contract (D10 v2) on the testkit's in-memory journal. */
class InMemoryJournalSchemaHashContractSpec : AbstractStepSchemaHashContract({ InMemoryJournal() })
