package dev.suspendo.postgres

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.shouldBe
import java.sql.Statement

/**
 * Rerunnability of the mutating migrations (issue #243 finding 8): the module never
 * auto-migrates, so an operator applying `db/V6`, `db/V7` or `db/V10` against a schema
 * that already carries their change (a replayed partial chain) must get a clean no-op,
 * not a failed `ALTER TABLE` — the V1-V5 convention (`IF NOT EXISTS` everywhere) holds
 * for the whole chain.
 */
class PostgresQueueMigrationRerunnabilitySpec : FunSpec({

    if (TestPostgres.available) {
        test("V6, V7 and V10 apply cleanly a second time and converge to the same schema") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA IF EXISTS suspendo_rerun CASCADE")
                    statement.execute("CREATE SCHEMA suspendo_rerun")
                    statement.execute("SET search_path TO suspendo_rerun")

                    // prerequisites of the three mutating migrations: the V4 signal
                    // tables (V7's targets) and the V5 queue table (V6's and V10's)
                    apply(statement, "db/V4__create_signals.sql")
                    apply(statement, "db/V5__create_queue_items.sql")

                    // first apply: the change lands
                    apply(statement, "db/V6__queue_item_failure_policy.sql")
                    apply(statement, "db/V7__update_replies.sql")
                    apply(statement, "db/V10__queue_controls.sql")

                    // second apply: a replayed chain must be a clean no-op
                    apply(statement, "db/V6__queue_item_failure_policy.sql")
                    apply(statement, "db/V7__update_replies.sql")
                    apply(statement, "db/V10__queue_controls.sql")

                    // the converged schema: one attempts column, the widened status
                    // check, the D22 columns, and the swapped claim index — exactly once
                    statement.executeQuery(
                        "SELECT count(*) FROM information_schema.columns " +
                            "WHERE table_schema = 'suspendo_rerun' AND table_name = 'suspendo_queue_items' " +
                            "AND column_name = 'attempts'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }
                    statement.executeQuery(
                        "SELECT count(*) FROM information_schema.columns " +
                            "WHERE table_schema = 'suspendo_rerun' AND table_name = 'suspendo_signals' " +
                            "AND column_name = 'expires_at'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }
                    statement.executeQuery(
                        "SELECT indexdef FROM pg_indexes WHERE schemaname = 'suspendo_rerun' " +
                            "AND indexname = 'suspendo_queue_items_pending'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getString("indexdef") shouldContain "(queue_name, priority DESC, updated_at, item_id)"
                    }
                    statement.executeQuery(
                        "SELECT count(*) FROM pg_indexes WHERE schemaname = 'suspendo_rerun' " +
                            "AND indexname = 'suspendo_queue_items_claimed'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }

                    statement.execute("DROP SCHEMA IF EXISTS suspendo_rerun CASCADE")
                }
            }
        }

        test("V11 applies cleanly a second time and converges to one fence column") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA IF EXISTS suspendo_fence_rerun CASCADE")
                    statement.execute("CREATE SCHEMA suspendo_fence_rerun")
                    statement.execute("SET search_path TO suspendo_fence_rerun")

                    // V11's prerequisite: the run header (created by V1)
                    apply(statement, "db/V1__create_step_journal.sql")

                    // first apply: the fence column lands with the DEFAULT 0
                    apply(statement, "db/V11__run_fence.sql")

                    // second apply: a replayed chain must be a clean no-op
                    apply(statement, "db/V11__run_fence.sql")

                    // the converged schema: one fence column on the run header
                    statement.executeQuery(
                        "SELECT count(*) FROM information_schema.columns " +
                            "WHERE table_schema = 'suspendo_fence_rerun' AND table_name = 'suspendo_workflows' " +
                            "AND column_name = 'fence'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }

                    statement.execute("DROP SCHEMA IF EXISTS suspendo_fence_rerun CASCADE")
                }
            }
        }

        test("V12 applies cleanly a second time and pre-V12 rows keep a NULL schema hash") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA IF EXISTS suspendo_schema_hash_rerun CASCADE")
                    statement.execute("CREATE SCHEMA suspendo_schema_hash_rerun")
                    statement.execute("SET search_path TO suspendo_schema_hash_rerun")

                    // V12's prerequisite: the step journal (created by V1),
                    // carrying one completion written before the upgrade —
                    // the pre-V12 shape has no schema_hash column at all
                    apply(statement, "db/V1__create_step_journal.sql")
                    statement.execute(
                        "INSERT INTO suspendo_step_journal (workflow_id, step_name, status, payload, attempt, updated_at) " +
                            "VALUES ('legacy-run', 'charge', 'COMPLETED', '{\"amount\":42}', 1, now())",
                    )

                    // first apply: the nullable column lands
                    apply(statement, "db/V12__add_step_schema_hash.sql")

                    // second apply: a replayed chain must be a clean no-op
                    apply(statement, "db/V12__add_step_schema_hash.sql")

                    // the converged schema: one schema_hash column on the step journal,
                    // and the pre-V12 row keeps NULL — a pre-guardrail row never gains one
                    statement.executeQuery(
                        "SELECT count(*) FROM information_schema.columns " +
                            "WHERE table_schema = 'suspendo_schema_hash_rerun' AND table_name = 'suspendo_step_journal' " +
                            "AND column_name = 'schema_hash'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }
                    statement.executeQuery(
                        "SELECT schema_hash FROM suspendo_step_journal WHERE workflow_id = 'legacy-run'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getString("schema_hash") shouldBe null
                    }

                    statement.execute("DROP SCHEMA IF EXISTS suspendo_schema_hash_rerun CASCADE")
                }
            }
        }

        test("V13 applies cleanly a second time and the pause flag survives a flag write") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA IF EXISTS suspendo_queue_pause_rerun CASCADE")
                    statement.execute("CREATE SCHEMA suspendo_queue_pause_rerun")
                    statement.execute("SET search_path TO suspendo_queue_pause_rerun")

                    // first apply: the controls table lands
                    apply(statement, "db/V13__queue_pause.sql")

                    // an operator pause write committed between the two applies:
                    // the replayed apply must keep it (a clean no-op, not a reset)
                    statement.execute(
                        "INSERT INTO suspendo_queue_controls (queue_name, paused) VALUES ('jobs', true)",
                    )

                    // second apply: a replayed chain must be a clean no-op
                    apply(statement, "db/V13__queue_pause.sql")

                    // the converged schema: one controls table, one flag — still paused
                    statement.executeQuery(
                        "SELECT count(*) FROM information_schema.tables " +
                            "WHERE table_schema = 'suspendo_queue_pause_rerun' AND table_name = 'suspendo_queue_controls'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }
                    statement.executeQuery(
                        "SELECT paused FROM suspendo_queue_controls WHERE queue_name = 'jobs'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getBoolean("paused") shouldBe true
                    }

                    statement.execute("DROP SCHEMA IF EXISTS suspendo_queue_pause_rerun CASCADE")
                }
            }
        }
    }
})

/** Applies a classpath migration statement by statement (the operator's manual psql flow). */
private fun apply(statement: Statement, resource: String) {
    val sql = TestPostgres::class.java.classLoader.getResourceAsStream(resource)!!
        .readBytes().decodeToString()
    val body = sql.lines().filterNot { it.trimStart().startsWith("--") }.joinToString("\n")
    body.split(';').map(String::trim).filter(String::isNotEmpty).forEach(statement::execute)
}
