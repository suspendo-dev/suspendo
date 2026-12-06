package dev.suspendo.postgres

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Verifies the V10 queue-controls upgrade (design notes, D22; issue #167) against a
 * real Postgres database at the pre-V10 shape (V5 + V6): the two added columns land
 * with the documented defaults (`priority` 0, `claimed_at` NULL), fresh inserts
 * default the same way, and both indexes exist at their D22 shapes — the claim
 * index swapped to the prioritized order (the V6 drop/recreate precedent), the new
 * trailing-window index created.
 */
class PostgresQueueControlsMigrationSpec : FunSpec({

    if (TestPostgres.available) {
        test("V10 upgrades a pre-V10 queue table in place: default-0 rows, swapped claim index, window index") {
            TestPostgres.withConnection { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("DROP SCHEMA IF EXISTS suspendo_pre_v10 CASCADE")
                    statement.execute("CREATE SCHEMA suspendo_pre_v10")
                    statement.execute("SET search_path TO suspendo_pre_v10")
                    // the exact V5+V6 shape: no priority, no claimed_at, the pre-D22 claim index
                    statement.execute(
                        """
                        CREATE TABLE suspendo_queue_items (
                            item_id           bigserial   PRIMARY KEY,
                            queue_name        text        NOT NULL,
                            deduplication_key text        NULL,
                            workflow_id       text        NOT NULL UNIQUE,
                            payload           jsonb       NULL,
                            status            text        NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD')),
                            leased_by         text        NULL,
                            lease_until       timestamptz NULL,
                            enqueued_at       timestamptz NOT NULL DEFAULT now(),
                            updated_at        timestamptz NOT NULL DEFAULT now(),
                            attempts          int         NOT NULL DEFAULT 0
                        )
                        """.trimIndent(),
                    )
                    statement.execute(
                        """
                        CREATE UNIQUE INDEX suspendo_queue_items_dedup
                            ON suspendo_queue_items (queue_name, deduplication_key)
                            WHERE deduplication_key IS NOT NULL
                        """.trimIndent(),
                    )
                    statement.execute(
                        """
                        CREATE INDEX suspendo_queue_items_pending
                            ON suspendo_queue_items (queue_name, updated_at ASC, item_id ASC)
                            WHERE status = 'PENDING'
                        """.trimIndent(),
                    )
                    statement.execute(
                        """
                        INSERT INTO suspendo_queue_items
                            (queue_name, deduplication_key, workflow_id, payload, status)
                        VALUES ('legacy', NULL, 'queue:legacy:1', '{}', 'PENDING'),
                               ('legacy', 'k2', 'queue:legacy:2', '{}', 'DEAD')
                        """.trimIndent(),
                    )

                    // apply the real V10 resource, statement by statement
                    val sql = TestPostgres::class.java.classLoader
                        .getResourceAsStream(QUEUE_CONTROLS_DDL_RESOURCE)!!
                        .readBytes().decodeToString()
                    sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach { stmt ->
                        statement.execute(stmt)
                    }

                    // existing rows ride along at the documented defaults
                    statement.executeQuery(
                        "SELECT priority, claimed_at FROM suspendo_pre_v10.suspendo_queue_items ORDER BY item_id",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt("priority") shouldBe 0
                        rs.getObject("claimed_at") shouldBe null
                        check(rs.next())
                        rs.getInt("priority") shouldBe 0
                        rs.getObject("claimed_at") shouldBe null
                    }

                    // a fresh insert without priority defaults to 0
                    statement.execute(
                        "INSERT INTO suspendo_pre_v10.suspendo_queue_items (queue_name, workflow_id, status) " +
                            "VALUES ('legacy', 'queue:legacy:3', 'PENDING')",
                    )
                    statement.executeQuery(
                        "SELECT priority FROM suspendo_pre_v10.suspendo_queue_items WHERE workflow_id = 'queue:legacy:3'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt("priority") shouldBe 0
                    }

                    // the claim index was swapped to the D22 shape (drop/recreate)
                    statement.executeQuery(
                        "SELECT indexdef FROM pg_indexes WHERE schemaname = 'suspendo_pre_v10' " +
                            "AND indexname = 'suspendo_queue_items_pending'",
                    ).use { rs ->
                        check(rs.next())
                        // pg_indexes normalizes the default ASC away: updated_at sits
                        // (ascending) between the DESC priority arm and item_id
                        rs.getString("indexdef") shouldContain "(queue_name, priority DESC, updated_at, item_id)"
                        rs.getString("indexdef") shouldContain "WHERE (status = 'PENDING'::text)"
                    }

                    // the trailing-window index for the rate gate exists
                    statement.executeQuery(
                        "SELECT count(*) FROM pg_indexes WHERE schemaname = 'suspendo_pre_v10' " +
                            "AND indexname = 'suspendo_queue_items_claimed'",
                    ).use { rs ->
                        check(rs.next())
                        rs.getInt(1) shouldBe 1
                    }

                    statement.execute("DROP SCHEMA IF EXISTS suspendo_pre_v10 CASCADE")
                }
            }
        }
    }
})
