package dev.suspendo.test

/**
 * The testkit's own in-memory journal against the canonical contract — the
 * same cases core's JournalProtocolSpec and future storage backends run.
 */
class InMemoryJournalContractSpec : AbstractJournalContract({ InMemoryJournal() })
