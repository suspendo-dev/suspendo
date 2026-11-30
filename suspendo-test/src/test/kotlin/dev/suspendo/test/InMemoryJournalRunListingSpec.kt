package dev.suspendo.test

/**
 * The testkit's in-memory journal against the canonical run-listing
 * capability contract (issue #26) — the same cases the Postgres backend runs.
 * No leases exist in-memory, so the lease-surfacing case is not registered.
 */
class InMemoryJournalRunListingSpec : AbstractRunListingContract<InMemoryJournal>({ InMemoryJournal() })
