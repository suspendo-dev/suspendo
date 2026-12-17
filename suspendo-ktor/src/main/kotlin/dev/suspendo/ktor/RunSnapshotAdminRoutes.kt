package dev.suspendo.ktor

import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.WorkflowId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import kotlinx.serialization.Serializable

/**
 * JSON wire format of a [RunSnapshot] for the admin route
 * `GET {basePath}/runs/{workflowId}/snapshot` (issue #278) — the same shape
 * [dev.suspendo.core.Suspendo.queryRun] answers, rendered in the existing
 * admin-listing conventions: distinct DTOs (the wire format is this module's
 * concern; `@Serializable` on the core types would drag a serialization
 * dependency into suspendo-core), the workflow id flattened to its string
 * value, enums as names, instants as ISO-8601 strings (absent as `null`).
 */
@Serializable
internal data class RunSnapshotDto(
    val workflowId: String,
    val header: RunSnapshotHeaderDto?,
    val steps: List<RunStepRowDto>,
    val pendingTimers: List<RunPendingTimerDto>,
    val openWaits: List<RunOpenWaitDto>,
)

/**
 * JSON wire format of a snapshot run header ([RunSnapshotHeader]): verdict,
 * last header write, admin fence. `null` in [RunSnapshotDto.header] for a
 * headerless run whose child rows exist.
 */
@Serializable
internal data class RunSnapshotHeaderDto(
    val status: String,
    val updatedAt: String,
    val fence: Long,
)

/**
 * JSON wire format of one payload-less snapshot step row ([RunStepRow]);
 * nullable fields mirror the recorded row exactly ([retryable]/
 * [errorMessage] absent on RUNNING/COMPLETED rows, [schemaHash] on a
 * pre-guardrail row, [updatedAt] for a backend without per-row timestamps).
 */
@Serializable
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
 * JSON wire format of one pending snapshot timer ([TimerRecord]): name and
 * deadline. The `SCHEDULED` status is not rendered — constant by
 * construction — and the owning workflow id is the route's `{workflowId}`.
 */
@Serializable
internal data class RunPendingTimerDto(
    val name: String,
    val dueAt: String,
)

/**
 * JSON wire format of one open snapshot wait ([SignalWaitRecord]): wait
 * name, awaited signal, pinned deadline. The `WAITING` status is not
 * rendered — constant by construction — and
 * [SignalWaitRecord.resolvedPayload] never renders: the snapshot is
 * payload-less, and a WAITING row carries none anyway.
 */
@Serializable
internal data class RunOpenWaitDto(
    val name: String,
    val signalName: String,
    val deadline: String?,
)

/** Flattens a journal [RunSnapshot] to its admin wire format (see [RunSnapshotDto]). */
internal fun RunSnapshot.toDto(): RunSnapshotDto = RunSnapshotDto(
    workflowId = workflowId.value,
    header = header?.toDto(),
    steps = steps.map { it.toDto() },
    pendingTimers = pendingTimers.map { it.toDto() },
    openWaits = openWaits.map { it.toDto() },
)

/** Flattens a snapshot run header (see [RunSnapshotHeaderDto]). */
internal fun RunSnapshotHeader.toDto(): RunSnapshotHeaderDto = RunSnapshotHeaderDto(
    status = status.name,
    updatedAt = updatedAt.toString(),
    fence = fence,
)

/** Flattens a snapshot step row (see [RunStepRowDto]). */
internal fun RunStepRow.toDto(): RunStepRowDto = RunStepRowDto(
    name = name,
    status = status.name,
    attempt = attempt,
    retryable = retryable,
    errorMessage = errorMessage,
    schemaHash = schemaHash,
    updatedAt = updatedAt?.toString(),
)

/** Flattens a snapshot pending timer (see [RunPendingTimerDto]). */
internal fun TimerRecord.toDto(): RunPendingTimerDto = RunPendingTimerDto(
    name = ref.name,
    dueAt = dueAt.toString(),
)

/** Flattens a snapshot open wait (see [RunOpenWaitDto]). */
internal fun SignalWaitRecord.toDto(): RunOpenWaitDto = RunOpenWaitDto(
    name = ref.waitName,
    signalName = signalName,
    deadline = deadline?.toString(),
)

/**
 * Serves `GET {basePath}/runs/{workflowId}/snapshot` (D24, issue #278):
 * renders the journal's per-run [RunSnapshot] — the same answer
 * [dev.suspendo.core.Suspendo.queryRun] gives — as [RunSnapshotDto] with
 * `200`; `404` when the id was never started (`null`: no header and no
 * child rows), `501` when the journal lacks the [RunQuery] capability. The
 * listing is bounded by construction (a run cannot hold more rows than the
 * distinct names its body declared), so it renders whole; the read never
 * touches the header, so it cannot reset the retention clock (D20 cost (b)).
 */
internal suspend fun ApplicationCall.handleRunSnapshot(query: RunQuery?) {
    if (query == null) {
        respondRunQueryCapabilityMissing()
        return
    }
    val workflowId = parameters["workflowId"].orEmpty()
    val snapshot = query.queryRun(WorkflowId(workflowId))
    when {
        snapshot == null -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no run with workflow id '$workflowId'"),
        )
        else -> respond(HttpStatusCode.OK, snapshot.toDto())
    }
}

/**
 * 501 with a clear reason: the journal lacks the [RunQuery] capability
 * (issue #278).
 */
private suspend fun ApplicationCall.respondRunQueryCapabilityMissing() {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto("journal does not implement dev.suspendo.core.RunQuery — run snapshot is unavailable"),
    )
}
