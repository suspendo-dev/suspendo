package dev.suspendo.sqlite

import dev.suspendo.core.EnqueueResult
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.sql.DriverManager
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * The queue claim's index health under the terminal-header anti-join (issue
 * #242 — the #195 style: the statement text itself is EXPLAINed so the plan is
 * exactly the one `claimNextItem` compiles). The expired-lease adoption branch
 * must stay on the `suspendo_queue_items_running` partial index with the
 * anti-join as one PK probe per candidate on `suspendo_workflows`
 * (`sqlite_autoindex_suspendo_workflows_1`), and the unguarded next-pending
 * branch must stay on `suspendo_queue_items_pending` — a PENDING item under a
 * FAILED header is the failure policy's capped-retry state and the operator
 * requeue's state, deliberately claimable.
 */
class SqliteQueueClaimHeaderGuardSpec : FunSpec({

    val dir = TestSqlite.newDirectory("queue-claim-guard")
    val jdbcUrl = TestSqlite.fileUrl(dir)
    val clock = VirtualClock(Instant.parse("2026-12-12T00:00:00Z"))
    val journal = SqliteJournal(jdbcUrl, clock = clock)

    afterSpec {
        journal.close()
        dir.toFile().deleteRecursively()
    }

    test("the expired-lease adoption keeps its index — the anti-join stays a header PK probe") {
        // provision the schema; the seeded rows are irrelevant to the plan shapes
        journal.enqueue("warmup", null).shouldBeInstanceOf<EnqueueResult.Accepted>()
        clock.advanceBy(2.seconds.toJavaDuration())
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN QUERY PLAN ${SELECT_EXPIRED_RUNNING.replace("?", "0")}").use { rows ->
                    val plan = buildString {
                        while (rows.next()) appendLine(rows.getString(4))
                    }
                    plan shouldContain "USING INDEX suspendo_queue_items_running" // the scan is not a table scan
                    plan shouldContain "SEARCH w USING INDEX sqlite_autoindex_suspendo_workflows_1" // the anti-join probes the header's PK
                }
            }
        }
    }

    test("the next-pending branch keeps its index and stays deliberately unguarded") {
        journal.enqueue("warmup-2", null).shouldBeInstanceOf<EnqueueResult.Accepted>()
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.executeQuery("EXPLAIN QUERY PLAN ${SELECT_NEXT_PENDING.replace("?", "0")}").use { rows ->
                    val plan = buildString {
                        while (rows.next()) appendLine(rows.getString(4))
                    }
                    plan shouldContain "USING INDEX suspendo_queue_items_pending" // the scan is not a table scan
                }
            }
        }
    }
})
