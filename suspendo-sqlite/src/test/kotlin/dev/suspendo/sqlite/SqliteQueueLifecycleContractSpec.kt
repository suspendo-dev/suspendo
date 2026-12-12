package dev.suspendo.sqlite

import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractQueueLifecycleContract
import dev.suspendo.test.VirtualClock
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant

/**
 * Shared [AbstractQueueLifecycleContract] (issue #216) against [SqliteJournal]:
 * the injected [VirtualClock] drives both the engine (timer deadlines, park
 * cadence) and the queue lease gates, and aging rewrites the stored header
 * write instants through the journal's own connection — the SQLite analogue of
 * the Postgres spec's in-SQL aging. The current journal is parked in a
 * companion holder because the constructor lambdas run while the spec instance
 * is still initializing (same shape as the testkit wiring). SQLite carries no
 * `AdminWriteOps`, so the kill/retry seams are the journal's kill and reopen
 * seams — the header/item verdict pair the real admin writes commit on
 * Postgres (the run-fence contract's posture).
 */
class SqliteQueueLifecycleContractSpec : AbstractQueueLifecycleContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock).also { current.latest = it } },
    pollerClock = { clock },
    advanceTime = { clock.advanceBy(it) },
    ageHeaders = { ids, olderThan ->
        runBlocking { checkNotNull(current.latest).ageWorkflowHeaders(ids, olderThan) }
    },
    finalizeRun = { journal, workflowId -> (journal as SqliteJournal).killWorkflowRuns(listOf(workflowId)) },
    reopenRun = { journal, workflowId -> (journal as SqliteJournal).reopenWorkflowHeaders(listOf(workflowId)) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-03T10:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        private val current = object {
            var latest: SqliteJournal? = null
        }
    }
}
