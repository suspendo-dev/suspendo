package dev.suspendo.test

import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant

/**
 * Shared [AbstractQueueLifecycleContract] (issue #216) against [InMemoryJournal]:
 * the injected [VirtualClock] drives both the engine (timer deadlines, park
 * cadence) and the queue lease gates, so the whole lifecycle matrix advances
 * without a single real sleep; header aging uses the journal's D20 seam. The
 * testkit journal carries no `AdminWriteOps`, so the kill/retry seams are the
 * journal's kill and reopen seams — the header/item verdict pair the real
 * admin writes commit on Postgres (the run-fence contract's posture).
 */
class InMemoryQueueLifecycleContractSpec : AbstractQueueLifecycleContract(
    newJournal = { InMemoryJournal(clock).also { holder.latest = it } },
    pollerClock = { clock },
    advanceTime = { clock.advanceBy(it) },
    ageHeaders = { ids, olderThan -> runBlocking { checkNotNull(holder.latest).ageWorkflowHeaders(ids, olderThan) } },
    finalizeRun = { journal, workflowId -> (journal as InMemoryJournal).killWorkflowRuns(listOf(workflowId)) },
    reopenRun = { journal, workflowId -> (journal as InMemoryJournal).reopenWorkflowHeaders(listOf(workflowId)) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-01T00:00:00Z"))

        /** Holds the journal the last [newJournal] call produced for the aging seam. */
        private val holder = object {
            var latest: InMemoryJournal? = null
        }
    }
}
