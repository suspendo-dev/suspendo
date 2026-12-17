package dev.suspendo.postgres

import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRunQueryContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import java.time.Duration

/**
 * The read-only run-query capability contract (design notes, D24; issue #277)
 * against real Postgres (Testcontainers; requires a Docker daemon — see the
 * module README). The factory resets the shared tables per case so snapshots
 * are asserted against a known-empty store. Step rows are durable here, so
 * the contract's durable-step-row cases run too.
 */
class PostgresJournalRunQuerySpec : AbstractRunQueryContract<PostgresJournal>(
    {
        if (TestPostgres.available) {
            TestPostgres.truncate()
            PostgresJournal(TestPostgres.dataSource)
        } else {
            null
        }
    },
    markTerminal = { journal, workflowId -> journal.markWorkflowCompleted(workflowId) },
    hasDurableStepRows = true,
) {
    init {
        if (TestPostgres.available) {
            test("a pruned run queries null — the read neither resurrects nor touches") {
                val journal = PostgresJournal(TestPostgres.dataSource)
                val wf = WorkflowId("run-query-pruned")
                journal.markWorkflowCompleted(wf)
                TestPostgres.ageWorkflowHeaders(listOf(wf), Duration.ofHours(2))
                journal.prune(Duration.ofHours(1), 10)

                // Children and header went together (children-first-header-last), so the
                // next dashboard poll answers null — never a headerless partial residue.
                Suspendo.queryRun(journal, wf).shouldBeNull()
            }
        }
    }
}
