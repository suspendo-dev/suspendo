package dev.suspendo.postgres

import dev.suspendo.core.WorkflowEventRecord
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset

/** Name of the outbound-events table created by [EVENTS_DDL_RESOURCE] (design notes, D21). */
internal const val WORKFLOW_EVENTS_TABLE_NAME: String = "suspendo_workflow_events"

/**
 * The latest-write-wins upsert (design notes, D21): one statement keyed on the
 * table's primary key `(workflow_id, event_name)` — a re-published name overwrites
 * payload and `published_at` (both written by Postgres `now()` only; the D4/D5
 * clock contract), so a replayed body refreshes its row instead of duplicating.
 * `RETURNING` reads the committed row back in the same statement, so the answered
 * record's instant is the database's, never an application value.
 */
private val UPSERT_EVENT = """
    INSERT INTO $WORKFLOW_EVENTS_TABLE_NAME (workflow_id, event_name, payload, published_at)
    VALUES (?, ?, CAST(? AS jsonb), now())
    ON CONFLICT (workflow_id, event_name) DO UPDATE
    SET payload = EXCLUDED.payload, published_at = now()
    RETURNING workflow_id, event_name, payload, published_at
""".trimIndent()

private val POLL_LATEST_EVENT = """
    SELECT workflow_id, event_name, payload, published_at
    FROM $WORKFLOW_EVENTS_TABLE_NAME
    WHERE workflow_id = ? AND event_name = ?
""".trimIndent()

/** The `after` bookmark filters reads only (`>` — the bookmark itself is never newer). */
private val POLL_LATEST_EVENT_AFTER = POLL_LATEST_EVENT + " AND published_at > ?"

/** Parameter bundle for [PostgresEventStore.publish]. */
internal data class PostgresEventWrite(
    val workflowId: WorkflowId,
    val eventName: String,
    val payload: String?,
)

/** SQL persistence helpers for [PostgresJournal]'s [dev.suspendo.core.EventJournal] implementation (D21). */
internal object PostgresEventStore {

    /**
     * Upserts the latest row for `(workflowId, eventName)` and answers the committed
     * record — the returned row always exists (the upsert's `RETURNING` never skips),
     * so a missing read-back means a corrupt journal and fails loudly.
     */
    internal fun publish(connection: Connection, write: PostgresEventWrite): WorkflowEventRecord =
        connection.prepareStatement(UPSERT_EVENT).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.eventName)
            statement.setString(3, write.payload)
            statement.executeQuery().use { rows ->
                check(rows.next()) {
                    "event upsert for (${write.workflowId.value}, ${write.eventName}) committed without returning a row"
                }
                rows.toWorkflowEventRecord()
            }
        }

    /**
     * One plain read of the latest row (D21 — no wait, no loop, no consumption):
     * `null` when the name was never published or nothing newer than [after] exists.
     */
    // LongParameterList: the D21 poll primitive (connection, workflow handle, event
    // name, bookmark) — the EventJournal override's own signature, mirrored one-to-one.
    @Suppress("LongParameterList")
    internal fun pollLatest(
        connection: Connection,
        workflowId: WorkflowId,
        eventName: String,
        after: Instant?,
    ): WorkflowEventRecord? {
        val sql = if (after == null) POLL_LATEST_EVENT else POLL_LATEST_EVENT_AFTER
        return connection.prepareStatement(sql).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setString(2, eventName)
            if (after != null) {
                statement.setObject(3, OffsetDateTime.ofInstant(after, ZoneOffset.UTC))
            }
            statement.executeQuery().use { rows -> if (rows.next()) rows.toWorkflowEventRecord() else null }
        }
    }
}

/** Reads the event row under the cursor as a [WorkflowEventRecord]. */
private fun ResultSet.toWorkflowEventRecord(): WorkflowEventRecord = WorkflowEventRecord(
    workflowId = WorkflowId(getString("workflow_id")),
    eventName = getString("event_name"),
    payload = getString("payload")?.let(::unwrapRawPayload), // callers read the exact string published (issue #191)
    publishedAt = getObject("published_at", OffsetDateTime::class.java).toInstant(),
)
