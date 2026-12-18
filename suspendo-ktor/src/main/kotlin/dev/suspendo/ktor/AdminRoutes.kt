package dev.suspendo.ktor

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.Clock
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSummary
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.WorkflowId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * JSON wire format of a [RunSummary] for the admin routes (issue #28).
 *
 * Deliberately a distinct DTO instead of making [RunSummary] `@Serializable`:
 * the wire format is this module's concern, while `RunSummary` is a core type
 * that would otherwise drag a serialization dependency into suspendo-core.
 * The mapping is mechanical: [workflowId][RunSummary.workflowId] flattens to
 * its string value, the [statusCounts][RunSummary.statusCounts] keys become
 * the [StepStatus][dev.suspendo.core.StepStatus] enum names, and the
 * instants render as ISO-8601 strings (absent as `null`, exactly as the
 * summary models backend-defined fields).
 */
@Serializable
internal data class RunSummaryDto(
    val workflowId: String,
    val statusCounts: Map<String, Int>,
    val lastActivityAt: String?,
    val leasedBy: String?,
    val leaseUntil: String?,
)

/**
 * JSON body of the admin routes' non-2xx responses (issue #28): a single
 * `error` field with a human-readable reason.
 */
@Serializable
internal data class AdminErrorDto(val error: String)

/**
 * JSON body of an accepted admin write operation (`POST .../retry` or
 * `POST .../kill`): echoes the target workflow id, action name, and status.
 */
@Serializable
internal data class AdminActionDto(
    val workflowId: String,
    val action: String,
    val status: String,
)

/** JSON wire format of a persisted [ScheduleRecord] for `GET {basePath}/schedules` (D16). */
@Serializable
internal data class ScheduleRecordDto(
    val scheduleId: String,
    val triggerType: String,
    val cronExpression: String?,
    val oneShotAt: String?,
    val zone: String,
    val status: String,
    val overlapPolicy: String,
    val nextDueAt: String?,
    val lastFiredAt: String?,
    val activeWorkflowId: String?,
)

/** JSON body of an accepted schedule admin write (`POST .../pause` or `POST .../resume`). */
@Serializable
internal data class ScheduleActionDto(
    val scheduleId: String,
    val action: String,
    val status: String,
)

/** JSON body of an accepted on-demand schedule trigger (`POST .../trigger`). */
@Serializable
internal data class ScheduleTriggerDto(
    val scheduleId: String,
    val action: String,
    val status: String,
    val workflowId: String,
    val scheduledAt: String,
)

/**
 * JSON wire format of one claimed backfill tick (`POST .../backfill`, issue #292):
 * the [ScheduleTriggerDto] shape extended to a list — one entry per claimed
 * `ClaimedSchedule` with its deterministic workflow id and the tick's instant.
 */
@Serializable
internal data class ScheduleBackfillTickDto(
    val scheduleId: String,
    val workflowId: String,
    val scheduledAt: String,
)

internal fun ScheduleRecord.toDto(): ScheduleRecordDto = ScheduleRecordDto(
    scheduleId = spec.id.value,
    triggerType = when (spec.trigger) {
        is ScheduleTrigger.Cron -> "CRON"
        is ScheduleTrigger.OneShot -> "ONE_SHOT"
    },
    cronExpression = (spec.trigger as? ScheduleTrigger.Cron)?.expression,
    oneShotAt = (spec.trigger as? ScheduleTrigger.OneShot)?.fireAt?.toString(),
    zone = spec.zone.id,
    status = status.name,
    overlapPolicy = spec.overlap.name,
    nextDueAt = nextDueAt?.toString(),
    lastFiredAt = lastFiredAt?.toString(),
    activeWorkflowId = activeWorkflowId?.value,
)

/**
 * Flattens a journal [RunSummary] to its admin wire format (see
 * [RunSummaryDto]).
 */
internal fun RunSummary.toDto(): RunSummaryDto = RunSummaryDto(
    workflowId = workflowId.value,
    statusCounts = statusCounts.mapKeys { (status, _) -> status.name },
    lastActivityAt = lastActivityAt?.toString(),
    leasedBy = leasedBy,
    leaseUntil = leaseUntil?.toString(),
)

/**
 * The admin routes registered by [Suspendo] under `basePath` when the
 * `admin { ... }` block is enabled:
 *
 * - `GET {basePath}/runs` — every listed run as a JSON array of
 *   [RunSummaryDto], in the journal's deterministic [RunListing] order.
 *   Optional filters (issue #287): `since` (an ISO-8601 instant — the keyset
 *   cursor on `lastActivityAt`, listing only runs strictly after it) and
 *   `limit` (a positive integer row cap). Both are passed down to the
 *   journal and applied by its backend query, never by `take()` on an
 *   unbounded result (the #136 rule); each defaults to unfiltered when
 *   absent or blank — the route has deliberately **no** default page size,
 *   keeping the unbounded listing this route has answered since issue #28
 *   exactly as it was. Invalid values respond `400` before the journal is
 *   consulted (200 / 400 / 501);
 * - `GET {basePath}/runs/{workflowId}` — one run, or 404 when no listed run
 *   carries that id;
 * - `GET {basePath}/runs/{workflowId}/snapshot` — the journal's per-run
 *   [RunSnapshot] (`Suspendo.queryRun`'s answer) rendered as
 *   [RunSnapshotDto], 404 when the id was never started, 501 when the
 *   journal lacks [RunQuery] (D24);
 * - `POST {basePath}/runs/{workflowId}/retry` — clears an orphaned/failed
 *   run's lease so a worker adopts it (202 / 404 / 409 live lease / 501);
 * - `POST {basePath}/runs/{workflowId}/kill` — marks non-completed steps
 *   non-retryable FAILED and releases any expired lease so workers never adopt
 *   the run again (202 / 404 / 409 live lease / 501);
 * - 501 (Not Implemented) — the bound journal lacks the required capability
 *   ([RunListing] for reads, [RunQuery] for the snapshot, [AdminWriteOps]
 *   for writes).
 */
// LongParameterList: one nullable capability per admin feature set (listing /
// query / writeOps) is the plugin's single-journal binding — the plugin casts
// the same journal per capability, and each null keeps its routes' 501 answer.
@Suppress("LongParameterList")
internal fun Route.suspendoAdminRoutes(
    basePath: String,
    listing: RunListing?,
    writeOps: AdminWriteOps? = null,
    query: RunQuery? = null,
) {
    route(basePath) {
        get("/runs") {
            if (listing == null) {
                call.respondCapabilityMissing()
            } else {
                val filter = call.resolveRunListQuery()
                if (filter != null) {
                    // The filters are applied by the journal's backend query (issue #287) —
                    // the route never materializes an unbounded listing only to trim it.
                    call.respond(HttpStatusCode.OK, listing.runs(filter).map { it.toDto() })
                }
            }
        }

        get("/runs/{workflowId}") {
            val workflowId = call.parameters["workflowId"].orEmpty()
            val run = listing?.runs()?.firstOrNull { it.workflowId.value == workflowId }
            when {
                listing == null -> call.respondCapabilityMissing()
                run == null -> call.respond(
                    HttpStatusCode.NotFound,
                    AdminErrorDto("no run with workflow id '$workflowId'"),
                )
                else -> call.respond(HttpStatusCode.OK, run.toDto())
            }
        }

        get("/runs/{workflowId}/snapshot") {
            call.handleRunSnapshot(query)
        }

        post("/runs/{workflowId}/retry") {
            call.handleAdminWrite(writeOps, action = "retry") { retry(it) }
        }

        post("/runs/{workflowId}/kill") {
            call.handleAdminWrite(writeOps, action = "kill") { kill(it) }
        }
    }
}

/**
 * The schedule admin routes mounted under [basePath] when `admin { ... }` is
 * enabled on a [ScheduleJournal]-capable journal:
 *
 * - `GET {basePath}/schedules` — every persisted schedule as a JSON array of
 *   [ScheduleRecordDto] (200 / 501);
 * - `POST {basePath}/schedules/{scheduleId}/pause` — the schedule-action
 *   mapping over `pauseSchedule` (202 / 404 / 409 not ACTIVE / 501);
 * - `POST {basePath}/schedules/{scheduleId}/resume` — the same mapping over
 *   `resumeSchedule` (202 / 404 / 409 not PAUSED / 501);
 * - `POST {basePath}/schedules/{scheduleId}/trigger` — claims the next due
 *   tick on demand (202 / 404 / 409 / 501);
 * - `POST {basePath}/schedules/{scheduleId}/delete` — the schedule-action
 *   mapping minus its conflict arm over `deleteSchedule` (202 / 404 / 501,
 *   issue #292).
 *
 * 501 (Not Implemented) — the bound journal lacks the [ScheduleJournal]
 * capability, mirroring the other capability-scoped admin route families.
 * The schedule backfill route (issue #292) is mounted separately — see
 * [suspendoScheduleBackfillAdminRoutes].
 */
internal fun Route.suspendoScheduleAdminRoutes(
    basePath: String,
    schedules: ScheduleJournal?,
    onTriggered: ((ClaimedSchedule) -> Unit)? = null,
) {
    route(basePath) {
        get("/schedules") {
            if (schedules == null) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    AdminErrorDto("journal does not implement dev.suspendo.core.ScheduleJournal — schedule listing is unavailable"),
                )
            } else {
                call.respond(HttpStatusCode.OK, schedules.listSchedules().map { it.toDto() })
            }
        }

        post("/schedules/{scheduleId}/pause") {
            call.handleScheduleAction(schedules, action = "pause") { pauseSchedule(it) }
        }

        post("/schedules/{scheduleId}/resume") {
            call.handleScheduleAction(schedules, action = "resume") {
                resumeSchedule(it, Clock.system.now())
            }
        }

        post("/schedules/{scheduleId}/trigger") {
            call.handleScheduleTrigger(schedules, Clock.system, onTriggered)
        }

        post("/schedules/{scheduleId}/delete") {
            // The schedule-action mapping minus its conflict arm (the #291 queue-pause
            // precedent): `deleteSchedule` is legal from both ACTIVE and PAUSED — the row
            // is removed so no future ticks fire while already-started runs continue — so
            // a `false` answer can only mean an absent row.
            if (schedules == null) {
                call.respond(
                    HttpStatusCode.NotImplemented,
                    AdminErrorDto("journal does not implement dev.suspendo.core.ScheduleJournal — schedule delete is unavailable"),
                )
            } else {
                val rawId = call.parameters["scheduleId"].orEmpty()
                if (schedules.deleteSchedule(ScheduleId(rawId))) {
                    call.respond(
                        HttpStatusCode.Accepted,
                        ScheduleActionDto(scheduleId = rawId, action = "delete", status = "deleted"),
                    )
                } else {
                    call.respond(
                        HttpStatusCode.NotFound,
                        AdminErrorDto("no schedule with id '$rawId'"),
                    )
                }
            }
        }
    }
}

private suspend fun ApplicationCall.handleScheduleTrigger(
    schedules: ScheduleJournal?,
    clock: Clock,
    onTriggered: ((ClaimedSchedule) -> Unit)?,
) {
    if (schedules == null) {
        respond(
            HttpStatusCode.NotImplemented,
            AdminErrorDto("journal does not implement dev.suspendo.core.ScheduleJournal — schedule trigger is unavailable"),
        )
        return
    }
    val rawId = parameters["scheduleId"].orEmpty()
    when (val result = schedules.triggerSchedule(ScheduleId(rawId), clock.now())) {
        is TriggerScheduleResult.Triggered -> {
            onTriggered?.invoke(result.claimed)
            respond(
                HttpStatusCode.Accepted,
                ScheduleTriggerDto(
                    scheduleId = rawId,
                    action = "trigger",
                    status = "triggered",
                    workflowId = result.claimed.workflowId.value,
                    scheduledAt = result.claimed.scheduledAt.toString(),
                ),
            )
        }
        TriggerScheduleResult.NotFound -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no schedule with id '$rawId'"),
        )
        is TriggerScheduleResult.NotActive -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("schedule '$rawId' cannot be triggered from status ${result.status}"),
        )
        is TriggerScheduleResult.OverlapSkipped -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto(
                "schedule '$rawId' already has active run '${result.activeWorkflowId.value}' (overlap policy SKIP)",
            ),
        )
        is TriggerScheduleResult.AlreadyTriggered -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("tick '${result.workflowId.value}' for schedule '$rawId' has already been triggered"),
        )
    }
}

private suspend fun ApplicationCall.handleScheduleAction(
    schedules: ScheduleJournal?,
    action: String,
    op: suspend ScheduleJournal.(ScheduleId) -> Boolean,
) {
    if (schedules == null) {
        respond(
            HttpStatusCode.NotImplemented,
            AdminErrorDto("journal does not implement dev.suspendo.core.ScheduleJournal — schedule $action is unavailable"),
        )
        return
    }
    val rawId = parameters["scheduleId"].orEmpty()
    val id = ScheduleId(rawId)
    val targetStatus = if (action == "pause") "paused" else "active"
    when {
        schedules.op(id) -> respond(
            HttpStatusCode.Accepted,
            ScheduleActionDto(scheduleId = rawId, action = action, status = targetStatus),
        )
        schedules.lookupSchedule(id) == null -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no schedule with id '$rawId'"),
        )
        else -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("schedule '$rawId' cannot transition via $action from its current status"),
        )
    }
}

private suspend fun ApplicationCall.handleAdminWrite(
    writeOps: AdminWriteOps?,
    action: String,
    op: suspend AdminWriteOps.(WorkflowId) -> AdminWriteResult,
) {
    if (writeOps == null) {
        respond(
            HttpStatusCode.NotImplemented,
            AdminErrorDto(
                "journal does not implement the dev.suspendo.core.AdminWriteOps capability — " +
                    "admin write operations are unavailable",
            ),
        )
        return
    }
    val workflowId = parameters["workflowId"].orEmpty()
    when (writeOps.op(WorkflowId(workflowId))) {
        AdminWriteResult.ACCEPTED -> respond(
            HttpStatusCode.Accepted,
            AdminActionDto(workflowId = workflowId, action = action, status = "accepted"),
        )
        AdminWriteResult.NOT_FOUND -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no run with workflow id '$workflowId'"),
        )
        AdminWriteResult.LIVE_LEASE -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("run '$workflowId' currently holds a live lease"),
        )
    }
}

/**
 * Parses the runs listing's `since` / `limit` query parameters into a
 * [RunListFilter] (issue #287), with the same validation conventions as the
 * queue item listing: an absent or blank parameter is absent from the filter
 * (unfiltered — deliberately no default page size, so the route's pre-#287
 * unbounded answer is unchanged), while an invalid value responds `400` with
 * a reason naming the parameter and the expected shape and yields `null`
 * ("already responded"). The journal capability check runs before this
 * parse, mirroring the queue routes' 501-before-400 order.
 */
private suspend fun ApplicationCall.resolveRunListQuery(): RunListFilter? {
    val rawSince = request.queryParameters["since"]
    val since = if (rawSince.isNullOrBlank()) {
        null
    } else {
        try {
            Instant.parse(rawSince)
        } catch (_: DateTimeParseException) {
            respond(
                HttpStatusCode.BadRequest,
                AdminErrorDto("invalid since '$rawSince' — expected an ISO-8601 instant"),
            )
            return null
        }
    }
    val rawLimit = request.queryParameters["limit"]
    val limit = if (rawLimit.isNullOrBlank()) {
        null
    } else {
        val parsedLimit = rawLimit.toIntOrNull()
        if (parsedLimit == null || parsedLimit <= 0) {
            respond(
                HttpStatusCode.BadRequest,
                AdminErrorDto("invalid limit '$rawLimit' — expected a positive integer"),
            )
            return null
        }
        parsedLimit
    }
    return RunListFilter(since = since, limit = limit)
}

/**
 * 501 with a clear reason: the journal lacks the [RunListing] capability
 * (issue #28).
 */
private suspend fun ApplicationCall.respondCapabilityMissing() {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto("journal does not implement the dev.suspendo.core.RunListing capability — run listing is unavailable"),
    )
}
