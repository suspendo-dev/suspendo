package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractQueueLifecycleContract
import dev.suspendo.test.VirtualClock
import java.time.Duration
import java.time.Instant

/**
 * Shared [AbstractQueueLifecycleContract] (issue #216) against real Postgres
 * (Testcontainers): queue gates are judged by Postgres `now()`, so advancing
 * time ages the queue rows' clocks in SQL (the issue-#186 seam) while the
 * engine clock is the spec's [VirtualClock]; header aging rewrites
 * `updated_at` against `now()` (the D20 seam). The kill/retry seams are the
 * real [AdminWriteOps] writes.
 */
class PostgresQueueLifecycleContractSpec : AbstractQueueLifecycleContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    pollerClock = { clock },
    advanceTime = { duration ->
        TestPostgres.ageQueueClocks(duration)
        clock.advanceBy(duration)
    },
    ageHeaders = { ids, olderThan -> TestPostgres.ageWorkflowHeaders(ids, olderThan) },
    finalizeRun = { journal, workflowId -> (journal as AdminWriteOps).kill(workflowId) },
    reopenRun = { journal, workflowId -> (journal as AdminWriteOps).retry(workflowId) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-05T00:00:00Z"))
    }
}
