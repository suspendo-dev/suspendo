package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.test.AbstractRunListingContract
import dev.suspendo.test.VirtualClock
import java.time.Instant

/**
 * The optional run-listing capability contract (issue #26) against SQLite —
 * the backend gains the capability together with the issue-#287 filters.
 * Every case journals into a fresh in-memory database, so listings are
 * asserted against a known-empty store. SQLite owns leases (judged by the
 * injected clock), so the contract's lease-surfacing case runs too.
 *
 * SQLite records timestamps on its injected [Clock], so the contract's
 * issue-#287 `since`-pagination cases run: the seeding seam moves the
 * journal's [VirtualClock] to the exact instant, then journals the run's
 * step — deterministic activity stamps, never a sleep.
 */
class SqliteJournalRunListingContractSpec : AbstractRunListingContract<SqliteJournal>(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = VirtualClock()) },
    hasLeases = true,
    seedRunWithActivity = { journal, workflowId, at ->
        (journal.clock as VirtualClock).advanceTo(at)
        journal.complete(StepRef(workflowId, "charge"), StepOutcome.Completed(null))
    },
)
