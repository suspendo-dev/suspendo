package dev.suspendo.postgres

import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractUpdateWithStartContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID

/**
 * Shared [AbstractUpdateWithStartContract] (D24 part 2) against real Postgres
 * (Testcontainers), plus the Postgres-only probes: the start race at the *journal*
 * level — two genuinely concurrent transactions on pooled connections, exactly one of
 * which claims the fresh header (`ON CONFLICT DO NOTHING`) while the loser re-reads the
 * claimed header and buffers — and the storage-level shape of the claim (the `RUNNING`
 * header row the send transaction wrote, fence untouched per issue #223, the update row
 * `PENDING` in the same transaction). Aging happens in database time
 * ([TestPostgres.ageWorkflowHeaders], the D4/D5 clock contract).
 */
class PostgresJournalUpdateWithStartContractSpec : AbstractUpdateWithStartContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    markTerminal = { journal, workflowId, completed ->
        val pg = journal as PostgresJournal
        if (completed) pg.markWorkflowCompleted(workflowId) else pg.markWorkflowFailed(workflowId)
    },
    ageHeaders = { ids, olderThan -> TestPostgres.ageWorkflowHeaders(ids, olderThan) },
) {
    init {
        if (TestPostgres.available) {
            // Global count assertions (the prune scan has no workflow filter), so every
            // test starts from an empty journal.
            beforeEach { TestPostgres.truncateAll() }

            test("journal-level race on real Postgres: exactly one transaction claims the fresh header") {
                val pg = PostgresJournal(TestPostgres.dataSource)
                val wf = WorkflowId("uws-pg-race-${UUID.randomUUID()}")

                val outcomes = coroutineScope {
                    (1..2).map { n ->
                        async { pg.sendUpdateWithStart(wf, "work", """{"n":$n}""", idempotencyKey = "k$n") }
                    }.map { it.await() }
                }

                outcomes.filterIsInstance<SendUpdateWithStartResult.Started>().size shouldBe 1
                outcomes.filterIsInstance<SendUpdateWithStartResult.Buffered>().size shouldBe 1
                // The claim is the header row: RUNNING, written by the winning transaction.
                TestPostgres.storedWorkflow(wf).status shouldBe StepStatus.RUNNING.name
            }

            test("storage level: the claim is the RUNNING header row plus the PENDING update row, one transaction") {
                val pg = PostgresJournal(TestPostgres.dataSource)
                val wf = WorkflowId("uws-pg-storage-${UUID.randomUUID()}")

                val started = pg.sendUpdateWithStart(wf, "work", """{"n":1}""")
                    .shouldBeInstanceOf<SendUpdateWithStartResult.Started>()

                // The engine claim never bumps the admin fence (issue #223) — only an
                // AdminWriteOps verdict does.
                TestPostgres.storedWorkflow(wf).status shouldBe StepStatus.RUNNING.name
                TestPostgres.storedWorkflow(wf).fence shouldBe 0L
                pg.listSignals(wf, "work").single().status shouldBe SignalStatus.PENDING
                pg.lookupUpdateReply(started.updateId) shouldBe UpdateReplyLookup.Awaiting
            }
        }
    }
}
