package dev.suspendo.test

/**
 * The testkit's in-memory journal against the canonical timer protocol contract
 * (design notes D4) — the same cases Postgres and SQLite backends run.
 */
class InMemoryJournalTimerContractSpec : AbstractTimerJournalContract({ InMemoryJournal() })
