package dev.suspendo.postgres

import dev.suspendo.test.AbstractRunListingContract

/**
 * The optional run-listing capability contract (issue #26) against a real
 * Postgres (Testcontainers; requires a Docker daemon — see the module README).
 * The factory resets the shared table per case so listings are asserted
 * against a known-empty store. Postgres owns leases, so the contract's
 * lease-surfacing case runs too.
 */
class PostgresJournalRunListingSpec : AbstractRunListingContract<PostgresJournal>(
    {
        if (TestPostgres.available) {
            TestPostgres.truncate()
            PostgresJournal(TestPostgres.dataSource)
        } else {
            null
        }
    },
    hasLeases = true,
)
