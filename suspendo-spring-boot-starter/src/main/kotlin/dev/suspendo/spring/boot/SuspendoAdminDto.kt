package dev.suspendo.spring.boot

import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.RunSummary
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.TimerRecord

/**
 * The admin endpoints' JSON wire formats (issue #293) — deliberately plain
 * data classes, serialized by the **application's own Jackson** through the
 * functional MVC converters (the wire format is this module's concern;
 * `@Serializable` on the core types would drag a serialization dependency
 * into suspendo-core). The mapping is the Ktor admin routes' wire contract,
 * verbatim: the workflow id flattens to its string value, enums render as
 * their names, instants render as ISO-8601 strings, and backend-optional
 * fields render absent as `null`. Every shape and field name matches the
 * Ktor DTO of the same name (`RunSummaryDto` in suspendo-ktor et al.), so a
 * dashboard reading the Ktor routes reads the Boot endpoints unchanged.
 */
internal data class RunSummaryDto(
    val workflowId: String,
    val statusCounts: Map<String, Int>,
    val lastActivityAt: String?,
    val leasedBy: String?,
    val leaseUntil: String?,
)

/** Body of every non-2xx admin response: one `error` field with a human-readable reason. */
internal data class AdminErrorDto(val error: String)

/**
 * Body of an accepted run admin write (`POST .../retry` or `POST .../kill`,
 * issue #294) — echoes the target workflow id, the action name, and the
 * status; the Ktor `AdminActionDto` of the same name.
 */
internal data class AdminActionDto(
    val workflowId: String,
    val action: String,
    val status: String,
)

/**
 * Body of an accepted queue item operator action (`POST .../requeue` or
 * `POST .../dead-letter`, issue #294); the Ktor `QueueItemActionDto` of the
 * same name.
 */
internal data class QueueItemActionDto(
    val itemId: Long,
    val queueName: String,
    val action: String,
    val status: String,
)

/**
 * The bounded prune's honest per-table outcome (`POST
 * {basePath}/retention/prune`, issue #294); the Ktor `RetentionPruneDto`
 * extended with `eventsDeleted` — the D21 outbound-event count the Ktor route
 * predates (its DTO still renders the pre-D21 field set, silently dropping a
 * table's deletions), while this DTO renders the current [PruneResult] whole.
 */
internal data class RetentionPruneDto(
    val prunedRuns: Int,
    val stepsDeleted: Int,
    val timersDeleted: Int,
    val signalsDeleted: Int,
    val signalWaitsDeleted: Int,
    val sideEffectsDeleted: Int,
    val queueItemsDeleted: Int,
    val eventsDeleted: Int,
)

/**
 * The per-run snapshot ([RunSnapshot]) rendered whole: header, payload-less
 * step rows, pending timers, open waits. `header` is `null` for a headerless
 * run whose child rows exist.
 */
internal data class RunSnapshotDto(
    val workflowId: String,
    val header: RunSnapshotHeaderDto?,
    val steps: List<RunStepRowDto>,
    val pendingTimers: List<RunPendingTimerDto>,
    val openWaits: List<RunOpenWaitDto>,
)

/** Snapshot run header ([RunSnapshotHeader]): verdict, last header write, admin fence. */
internal data class RunSnapshotHeaderDto(
    val status: String,
    val updatedAt: String,
    val fence: Long,
)

/**
 * One snapshot step row ([RunStepRow]) — payload-less, nullable fields
 * mirroring the recorded row exactly.
 */
internal data class RunStepRowDto(
    val name: String,
    val status: String,
    val attempt: Int,
    val retryable: Boolean?,
    val errorMessage: String?,
    val schemaHash: String?,
    val updatedAt: String?,
)

/**
 * One pending snapshot timer ([TimerRecord]): name and deadline. The
 * `SCHEDULED` status is constant by construction, the owning workflow id is
 * the route's `{workflowId}`.
 */
internal data class RunPendingTimerDto(
    val name: String,
    val dueAt: String,
)

/** One open snapshot wait ([SignalWaitRecord]): wait name, awaited signal, pinned deadline. */
internal data class RunOpenWaitDto(
    val name: String,
    val signalName: String,
    val deadline: String?,
)

/** One registered queue's operator counts (`GET {basePath}/queues`). */
internal data class QueueSummaryDto(
    val name: String,
    val depth: Long,
    val dead: Long,
)

/** One persisted queue item (`GET {basePath}/queues/{queueName}/items`). */
internal data class QueueItemDto(
    val itemId: Long,
    val queueName: String,
    val deduplicationKey: String?,
    val workflowId: String,
    val payload: String?,
    val status: String,
    val leasedBy: String?,
    val leaseUntil: String?,
    val enqueuedAt: String?,
    val attempts: Int,
)

/** The retention dry run (`GET {basePath}/retention/count`): how many terminal runs would prune right now. */
internal data class RetentionCountDto(val prunable: Int)

/** Flattens a journal [RunSummary] to its admin wire format (see [RunSummaryDto]). */
internal fun RunSummary.toDto(): RunSummaryDto = RunSummaryDto(
    workflowId = workflowId.value,
    statusCounts = statusCounts.mapKeys { (status, _) -> status.name },
    lastActivityAt = lastActivityAt?.toString(),
    leasedBy = leasedBy,
    leaseUntil = leaseUntil?.toString(),
)

/** Flattens a journal [RunSnapshot] to its admin wire format (see [RunSnapshotDto]). */
internal fun RunSnapshot.toDto(): RunSnapshotDto = RunSnapshotDto(
    workflowId = workflowId.value,
    header = header?.toDto(),
    steps = steps.map { it.toDto() },
    pendingTimers = pendingTimers.map { it.toDto() },
    openWaits = openWaits.map { it.toDto() },
)

internal fun RunSnapshotHeader.toDto(): RunSnapshotHeaderDto = RunSnapshotHeaderDto(
    status = status.name,
    updatedAt = updatedAt.toString(),
    fence = fence,
)

internal fun RunStepRow.toDto(): RunStepRowDto = RunStepRowDto(
    name = name,
    status = status.name,
    attempt = attempt,
    retryable = retryable,
    errorMessage = errorMessage,
    schemaHash = schemaHash,
    updatedAt = updatedAt?.toString(),
)

internal fun TimerRecord.toDto(): RunPendingTimerDto = RunPendingTimerDto(
    name = ref.name,
    dueAt = dueAt.toString(),
)

internal fun SignalWaitRecord.toDto(): RunOpenWaitDto = RunOpenWaitDto(
    name = ref.waitName,
    signalName = signalName,
    deadline = deadline?.toString(),
)

/** Flattens a journal [QueueItemRecord] to its admin wire format (see [QueueItemDto]). */
internal fun QueueItemRecord.toDto(): QueueItemDto = QueueItemDto(
    itemId = itemId.value,
    queueName = queueName,
    deduplicationKey = deduplicationKey,
    workflowId = workflowId.value,
    payload = payload,
    status = status.name,
    leasedBy = leasedBy,
    leaseUntil = leaseUntil?.toString(),
    enqueuedAt = enqueuedAt?.toString(),
    attempts = attempts,
)

/**
 * Flattens the engine's [PruneResult] to its admin wire format (see
 * [RetentionPruneDto]): every count is rows actually deleted, one field per
 * journal table (D20).
 */
internal fun PruneResult.toDto(): RetentionPruneDto = RetentionPruneDto(
    prunedRuns = prunedRuns,
    stepsDeleted = stepsDeleted,
    timersDeleted = timersDeleted,
    signalsDeleted = signalsDeleted,
    signalWaitsDeleted = signalWaitsDeleted,
    sideEffectsDeleted = sideEffectsDeleted,
    queueItemsDeleted = queueItemsDeleted,
    eventsDeleted = eventsDeleted,
)
