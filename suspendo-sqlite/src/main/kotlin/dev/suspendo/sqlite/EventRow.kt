package dev.suspendo.sqlite

import dev.suspendo.core.WorkflowEventRecord
import dev.suspendo.core.WorkflowId
import java.sql.Connection
import java.sql.ResultSet
import java.time.Instant

/** Name of the outbound-events table provisioned by the bundled DDL (design notes, D21). */
internal const val WORKFLOW_EVENTS_TABLE_NAME: String = "suspendo_workflow_events"

/**
 * The latest-write-wins upsert (design notes, D21): one statement keyed on the
 * table's primary key `(workflow_id, event_name)` — a re-published name overwrites
 * payload and `published_at` (both written by the journal's injected
 * [Clock][dev.suspendo.core.Clock] only — the embedded divergence: SQLite has no
 * database clock, the D4/D5 posture), so a replayed body refreshes its row instead
 * of duplicating. Timestamps are epoch millis, the module's storage type for instants.
 */
private val UPSERT_EVENT = """
    INSERT INTO $WORKFLOW_EVENTS_TABLE_NAME (workflow_id, event_name, payload, published_at)
    VALUES (?, ?, ?, ?)
    ON CONFLICT (workflow_id, event_name) DO UPDATE
    SET payload = excluded.payload, published_at = excluded.published_at
""".trimIndent()

private val POLL_LATEST_EVENT = """
    SELECT workflow_id, event_name, payload, published_at
    FROM $WORKFLOW_EVENTS_TABLE_NAME
    WHERE workflow_id = ? AND event_name = ?
""".trimIndent()

/** The `after` bookmark filters reads only (`>` — the bookmark itself is never newer). */
private val POLL_LATEST_EVENT_AFTER = POLL_LATEST_EVENT + " AND published_at > ?"

/** The row-count seam behind the shared events contract's replay-idempotency pin. */
private val COUNT_EVENT_ROWS = """
    SELECT count(*) AS row_count
    FROM $WORKFLOW_EVENTS_TABLE_NAME
    WHERE workflow_id = ? AND event_name = ?
""".trimIndent()

/** Parameter bundle for [SqliteEventStore.publish] — the instant is the journal clock's. */
internal data class SqliteEventWrite(
    val workflowId: WorkflowId,
    val eventName: String,
    val payload: String?,
    val publishedAtEpochMillis: Long,
)

/** SQL persistence helpers for [SqliteJournal]'s [dev.suspendo.core.EventJournal] implementation (D21). */
internal object SqliteEventStore {

    /**
     * Upserts the latest row for `(workflowId, eventName)` and reads the committed
     * row back in the same transaction — the answered record's instant is the
     * stored value, never an application guess; a missing read-back means a corrupt
     * journal and fails loudly (the `SqliteJournal.complete` read-back pattern —
     * SQLite's analogue of the Postgres upsert's `RETURNING`).
     */
    internal fun publish(connection: Connection, write: SqliteEventWrite): WorkflowEventRecord {
        connection.prepareStatement(UPSERT_EVENT).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.eventName)
            statement.setString(3, write.payload)
            statement.setLong(4, write.publishedAtEpochMillis)
            statement.executeUpdate()
        }
        return connection.prepareStatement(POLL_LATEST_EVENT).use { statement ->
            statement.setString(1, write.workflowId.value)
            statement.setString(2, write.eventName)
            statement.executeQuery().use { rows ->
                check(rows.next()) {
                    "event upsert for (${write.workflowId.value}, ${write.eventName}) committed without a readable row"
                }
                rows.toWorkflowEventRecord()
            }
        }
    }

    /**
     * One plain read of the latest row (D21 — no wait, no loop, no consumption):
     * `null` when the name was never published or nothing newer than [after] exists.
     * The stored epoch millis and the bookmark compare directly — both live on the
     * same journal clock.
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
                statement.setLong(3, after.toEpochMilli())
            }
            statement.executeQuery().use { rows -> if (rows.next()) rows.toWorkflowEventRecord() else null }
        }
    }

    /** The shared events contract's storage-level seam: rows stored for `(workflowId, eventName)` — 0 or 1 (the PK). */
    internal fun storedRowCount(connection: Connection, workflowId: WorkflowId, eventName: String): Int =
        connection.prepareStatement(COUNT_EVENT_ROWS).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setString(2, eventName)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "event row count for (${workflowId.value}, $eventName) returned no aggregate row" }
                rows.getInt("row_count")
            }
        }
}

/** Reads the event row under the cursor as a [WorkflowEventRecord]. */
private fun ResultSet.toWorkflowEventRecord(): WorkflowEventRecord = WorkflowEventRecord(
    workflowId = WorkflowId(getString("workflow_id")),
    eventName = getString("event_name"),
    payload = getString("payload"),
    publishedAt = Instant.ofEpochMilli(getLong("published_at")),
)
