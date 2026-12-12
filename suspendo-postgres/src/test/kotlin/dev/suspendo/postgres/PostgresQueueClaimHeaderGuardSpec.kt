package dev.suspendo.postgres

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

/**
 * The queue claim's index health under the terminal-header anti-join (issue
 * #242): the expired-lease adoption branch must stay on the
 * `suspendo_queue_items_running` partial index with the anti-join as one PK
 * probe per candidate on `suspendo_workflows_pkey`, and the unguarded
 * next-pending branch must stay on `suspendo_queue_items_pending`.
 *
 * Postgres' cost-based planner picks seq scans at unit-test scale, so the
 * EXPLAIN runs with `enable_seqscan`/`enable_bitmapscan` off: the pin asserts
 * the statement's index-ability — the indexes the claim compiles to on a
 * production-size table — not the planner's cheapest shape at unit scale.
 */
class PostgresQueueClaimHeaderGuardSpec : FunSpec({

    if (TestPostgres.available) {
        test("the expired-lease adoption keeps its index — the anti-join stays a header PK probe") {
            seedHeaderStatistics()
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { it.execute("ANALYZE") }
                connection.createStatement().use { it.execute("SET enable_seqscan = off; SET enable_bitmapscan = off") }
                connection.createStatement().use { statement ->
                    statement.executeQuery("EXPLAIN ${SELECT_EXPIRED_RUNNING.replace("?", "'x'")}").use { rows ->
                        val plan = buildString {
                            while (rows.next()) appendLine(rows.getString(1))
                        }
                        plan shouldContain "Index Scan using suspendo_queue_items_running" // the scan is not a table scan
                        plan shouldContain "Nested Loop Anti Join" // per-candidate probe, not a materialized join
                        plan shouldContain "Index Scan using suspendo_workflows_pkey" // the anti-join probes the header's PK
                        plan shouldContain "Index Cond: (workflow_id = q.workflow_id)"
                    }
                }
            }
        }

        test("the next-pending branch keeps its index and stays deliberately unguarded") {
            seedHeaderStatistics()
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { it.execute("SET enable_seqscan = off; SET enable_bitmapscan = off") }
                connection.createStatement().use { statement ->
                    statement.executeQuery("EXPLAIN ${SELECT_NEXT_PENDING.replace("?", "'x'")}").use { rows ->
                        val plan = buildString {
                            while (rows.next()) appendLine(rows.getString(1))
                        }
                        plan shouldContain "Index Scan using suspendo_queue_items_pending" // the scan is not a table scan
                        plan shouldNotContain "Anti Join" // a PENDING item under a FAILED header stays claimable
                    }
                }
            }
        }
    }
})

/**
 * Seeds enough run headers (terminal ones among them) for the planner's
 * statistics to be realistic, plus the RUNNING item the adoption branch's
 * literal `'x'` queue name resolves against. Nothing here is asserted — the
 * rows only give EXPLAIN real counts to reason about.
 */
private suspend fun seedHeaderStatistics() {
    kotlinx.coroutines.runBlocking {
        val journal = PostgresJournal(TestPostgres.dataSource)
        repeat(200) { i ->
            val failed = journal.enqueue("guard-$i", null) as EnqueueResult.Accepted
            journal.markWorkflowFailed(failed.workflowId)
            journal.markWorkflowCompleted(WorkflowId("guard-done-$i"))
        }
    }
    TestPostgres.withConnection { connection ->
        connection.prepareStatement(
            "INSERT INTO $QUEUE_ITEMS_TABLE_NAME (queue_name, workflow_id, payload, status, enqueued_at, updated_at) " +
                "VALUES ('x', 'guard-running', NULL, 'RUNNING', now(), now()) " +
                "ON CONFLICT (workflow_id) DO NOTHING",
        ).use { it.executeUpdate() }
    }
}
