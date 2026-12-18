package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.DriverManager

/**
 * The run listing's index health with the issue-#287 filters (the #242 style:
 * the statement text itself is EXPLAINed so the plan is exactly the one the
 * listing compiles). Every `(since, limit)` variant must stay a grouped scan
 * ordered by the step journal's primary-key autoindex on
 * `(workflow_id, step_name)` — the workflow-id order the grouping and the
 * `ORDER BY` need comes out of the index, so no `TEMP B-TREE` is materialized,
 * and the `LIMIT` truncates the scan instead of materializing the unbounded
 * result. No listing-specific index exists or is needed: the cursor filters
 * `max(updated_at)` per group (an aggregate `last_activity_at` is not a
 * column), which no b-tree can pre-filter.
 */
class SqliteJournalRunListingIndexSpec : FunSpec({

    val dir = TestSqlite.newDirectory("run-listing-index")
    val jdbcUrl = TestSqlite.fileUrl(dir)
    val journal = SqliteJournal(jdbcUrl)

    afterSpec {
        journal.close()
        dir.toFile().deleteRecursively()
    }

    test("every listing variant keeps the PK-ordered grouped scan — no temp b-tree") {
        // provision the schema; the seeded row is irrelevant to the plan shapes
        journal.enqueue("warmup", null).shouldBeInstanceOf<dev.suspendo.core.EnqueueResult.Accepted>()
        for (statement in listOf(RUN_LISTING, RUN_LISTING_SINCE, RUN_LISTING_LIMITED, RUN_LISTING_SINCE_LIMITED)) {
            DriverManager.getConnection(jdbcUrl).use { connection ->
                connection.createStatement().use { statement2 ->
                    statement2.executeQuery("EXPLAIN QUERY PLAN ${explainable(statement)}").use { rows ->
                        val plan = buildString {
                            while (rows.next()) appendLine(rows.getString(4))
                        }
                        plan shouldContain "SCAN suspendo_step_journal USING INDEX sqlite_autoindex_suspendo_step_journal_1"
                        plan shouldNotContain "TEMP B-TREE" // the order comes out of the index, not a sort
                    }
                }
            }
        }
    }

    test("the cursor and the limit ride the same grouped scan") {
        journal.complete(StepRef(WorkflowId("listing-plan-warmup"), "charge"), StepOutcome.Completed(null))
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN QUERY PLAN ${explainable(RUN_LISTING_SINCE_LIMITED)}").use { rows ->
                    val plan = buildString {
                        while (rows.next()) appendLine(rows.getString(4))
                    }
                    plan shouldContain "SCAN suspendo_step_journal USING INDEX sqlite_autoindex_suspendo_step_journal_1"
                    plan shouldNotContain "TEMP B-TREE"
                }
            }
        }
    }
})

/**
 * Binds the statement's placeholders as EXPLAIN-visible literals: the lease
 * cursors bound in the `FILTER` clauses (every variant has two), then the
 * `since` instant (when the variant has one), then the limit (when the
 * variant has one). The statement shapes are fixed, so the textual
 * substitution compiles to exactly the statements the journal runs.
 */
private fun explainable(statement: String): String {
    var sql = statement.replaceFirst("?", "0").replaceFirst("?", "0")
    if (sql.contains("HAVING")) sql = sql.replaceFirst("?", "'1767225600000'")
    if (sql.contains("LIMIT ?")) sql = sql.replace("LIMIT ?", "LIMIT 5")
    return sql
}
