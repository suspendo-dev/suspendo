package dev.suspendo.test

/** Runs the shared [AbstractScheduleJournalContract] (D16) against the testkit [InMemoryJournal]. */
class InMemoryJournalScheduleContractSpec : AbstractScheduleJournalContract({ InMemoryJournal() })
