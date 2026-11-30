package dev.suspendo.test

/**
 * The testkit's in-memory journal against the canonical status-counts
 * capability contract (issue #20) — the same cases the Postgres backend runs.
 */
class InMemoryJournalStatusCountsSpec : AbstractStepStatusCountsContract<InMemoryJournal>({ InMemoryJournal() })
