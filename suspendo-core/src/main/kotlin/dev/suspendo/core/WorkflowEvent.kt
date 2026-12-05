package dev.suspendo.core

import kotlinx.serialization.KSerializer
import java.time.Instant

/**
 * One persisted outbound workflow event at the journal level (design notes, D21):
 * the latest value [WorkflowContext.publishEvent] wrote for `(workflowId, eventName)`,
 * carried as its serialized JSON [payload] (D7/D13) — the journal's native currency,
 * the `QueueItemRecord`/`UpdateReplyRecord` pattern. Decoded caller-side by
 * [Suspendo.pollEvent] into a [WorkflowEvent].
 *
 * The row is a mutable latest-write-wins projection, not journal history: a
 * re-published name overwrites [payload] and [publishedAt] in place, so
 * [publishedAt] is the instant of the **last** publish — the change-detection
 * bookmark [Suspendo.pollEvent]'s `after` filters with. It is written by the
 * backend clock only (Postgres `now()` / the embedded journal's injected
 * [Clock]) — the application never passes a timestamp for it (the D4/D5 posture).
 */
public data class WorkflowEventRecord(
    public val workflowId: WorkflowId,
    public val eventName: String,
    public val payload: String?,

    /** The backend-clock instant of the latest publish of this event name. */
    public val publishedAt: Instant,
)

/**
 * The decoded outbound event [Suspendo.pollEvent] answers with (design notes, D21):
 * [WorkflowEventRecord]'s JSON [payload] decoded via the poll's D7 codec.
 *
 * [payload] is `null` only when the workflow published a `null` value and the
 * expected type is nullable — a null payload decoded into a non-nullable type
 * fails with [PayloadDecodeException] (the D7 null-payload rule, the
 * `UpdateHandle.reply` decode convention).
 */
public data class WorkflowEvent<T>(
    public val workflowId: WorkflowId,
    public val eventName: String,
    public val payload: T?,
    public val publishedAt: Instant,
)

/**
 * Optional backend capability for outbound workflow events (design notes, D21) —
 * the established fail-fast posture (`UnsupportedOperationException` on a backend
 * without it, exactly like [SideEffectJournal] / [ScheduleJournal] / [SignalJournal] /
 * [QueueJournal] / [UpdateJournal] / [RetentionOps]). Implemented by backends that
 * provision the additive V9 event table (`PostgresJournal`, `SqliteJournal`,
 * testkit `InMemoryJournal`); calling [WorkflowContext.publishEvent] or
 * [Suspendo.pollEvent] on a journal without this capability fails fast.
 *
 * Storage contract (one row per `(workflowId, eventName)`, latest write wins):
 *
 * - [publishEventRecord] is a single-statement upsert keyed on the row's primary
 *   key — a re-published name overwrites payload and `published_at`, never
 *   duplicating (replay safety comes from the PK, not from comparison). The
 *   timestamp is written by the backend clock only; nothing the caller passes
 *   ever writes a clock-owned column.
 * - [pollLatestEvent] is one plain read of the latest row, optionally filtered
 *   by the `after` bookmark — no wait, no loop, no consumption. Many readers
 *   poll one row forever; a row has no lifecycle (no `PENDING`/`CONSUMED`, no
 *   deadline) and is pruned with its run by the D20 retention children list.
 */
public interface EventJournal {

    /**
     * Upserts the latest value for `(workflowId, eventName)` carrying serialized
     * JSON [payload] (D7/D13) and returns the committed row, whose [WorkflowEventRecord.publishedAt]
     * is the backend clock's instant of **this** publish. Idempotent under replay by
     * construction: the same deterministic body re-publishes onto the same row —
     * a refresh, never a duplicate row.
     */
    public suspend fun publishEventRecord(
        workflowId: WorkflowId,
        eventName: String,
        payload: String?,
    ): WorkflowEventRecord

    /**
     * One plain read of the latest row for `(workflowId, eventName)` — `null` when the
     * name was never published **or** nothing newer than [after] exists (the change-detection
     * bookmark: pass the [WorkflowEventRecord.publishedAt] last observed; timestamps are
     * backend-clock, so the bookmark only filters reads). The single read answers
     * immediately — no wait, no paced loop, no consumption. A `null` cannot
     * distinguish "never published" from "pruned with its run" (D21 hard part 1):
     * it honestly means "nothing readable".
     */
    public suspend fun pollLatestEvent(
        workflowId: WorkflowId,
        eventName: String,
        after: Instant? = null,
    ): WorkflowEventRecord?
}

/**
 * Null-payload decode rule shared with the update reply ([UpdateHandle.reply]) and
 * the D17 signal wait ([SignalCall]): a `null` payload decodes only into nullable
 * types (D7) — decoding it into a non-nullable type is a drift, not a null.
 */
internal fun <T> decodeEventPayload(
    record: WorkflowEventRecord,
    serializer: KSerializer<T>,
    codec: StepCodec,
): T? {
    val payload = record.payload
    return if (payload != null) {
        codec.decode(payload, serializer)
    } else if (serializer.descriptor.isNullable) {
        null
    } else {
        throw PayloadDecodeException(
            "Event '${record.eventName}' of workflow '${record.workflowId.value}' was published " +
                "with null payload, expected non-nullable ${serializer.descriptor.serialName}",
            IllegalStateException("null event payload for '${record.eventName}' of '${record.workflowId.value}'"),
        )
    }
}
