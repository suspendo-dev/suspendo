package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking

/**
 * The run listing's index health with the issue-#287 filters (the #242
 * convention): every `(since, limit)` statement variant must stay a grouped
 * scan over `suspendo_step_journal`'s primary-key index — the workflow-id
 * order the grouping and the `ORDER BY` need comes out of the index itself,
 * so the plan needs no `Sort` node, the `HAVING` cursor is evaluated on the
 * aggregate, and the `LIMIT` truncates the scan instead of materializing the
 * unbounded result. No listing-specific index exists or is needed: the
 * cursor filters `max(updated_at)` per group (an aggregate `last_activity_at`
 * is not a column), which no b-tree can pre-filter.
 *
 * Postgres' cost-based planner picks seq scans at unit-test scale, so the
 * EXPLAIN runs with `enable_seqscan`/`enable_bitmapscan` off: the pin asserts
 * the statement's index-ability — the shape the listing compiles to on a
 * production-size table — not the planner's cheapest shape at unit scale.
 */
class PostgresRunListingIndexSpec : FunSpec({

    if (TestPostgres.available) {
        test("every listing variant stays on the step journal's PK index with no sort") {
            seedListingStatistics()
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { it.execute("ANALYZE") }
                connection.createStatement().use { it.execute("SET enable_seqscan = off") }
                connection.createStatement().use { it.execute("SET enable_bitmapscan = off") }
                for (statement in listOf(RUN_LISTING, RUN_LISTING_SINCE, RUN_LISTING_LIMITED, RUN_LISTING_SINCE_LIMITED)) {
                    connection.createStatement().use { explain ->
                        explain.executeQuery("EXPLAIN ${explainable(statement)}").use { rows ->
                            val plan = buildString {
                                while (rows.next()) appendLine(rows.getString(1))
                            }
                            plan shouldContain "Index Scan using suspendo_step_journal_pkey" // not a table scan
                            plan shouldNotContain "Sort" // the workflow-id order comes out of the index
                        }
                    }
                }
            }
        }

        test("the cursor filters the aggregate and the limit truncates the scan") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { explain ->
                    explain.executeQuery("EXPLAIN ${explainable(RUN_LISTING_SINCE_LIMITED)}").use { rows ->
                        val plan = buildString {
                            while (rows.next()) appendLine(rows.getString(1))
                        }
                        plan shouldContain "Index Scan using suspendo_step_journal_pkey"
                        plan shouldContain "GroupAggregate" // one grouped scan, not a materialized listing
                        plan shouldContain "Filter: (max(updated_at)"
                        plan shouldContain "Limit"
                    }
                }
            }
        }
    }
})

/**
 * Binds the statement's placeholders as EXPLAIN-visible literals: the cursor
 * (when the variant has one) as a timestamptz literal, the limit (when the
 * variant has one) as an integer. The statement shapes are fixed, so the
 * textual substitution compiles to exactly the statements the journal runs.
 */
private fun explainable(statement: String): String {
    var sql = statement
    if (sql.contains("HAVING")) sql = sql.replaceFirst("?", "'2026-01-01T00:00:00Z'")
    if (sql.contains("LIMIT ?")) sql = sql.replace("LIMIT ?", "LIMIT 5")
    return sql
}

/**
 * Seeds enough journaled runs for the planner's statistics to be realistic.
 * Nothing here is asserted — the rows only give EXPLAIN real counts to
 * reason about.
 */
private suspend fun seedListingStatistics() {
    runBlocking {
        val journal = PostgresJournal(TestPostgres.dataSource)
        repeat(200) { i ->
            journal.complete(StepRef(WorkflowId("listing-plan-$i"), "charge"), StepOutcome.Completed(null))
        }
    }
}
