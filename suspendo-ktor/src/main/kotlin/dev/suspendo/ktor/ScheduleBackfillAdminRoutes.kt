package dev.suspendo.ktor

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import java.time.Duration
import java.time.Instant

/**
 * Flattens one claimed backfill [ClaimedSchedule] to its admin wire format (see
 * [ScheduleBackfillTickDto]).
 */
internal fun ClaimedSchedule.toBackfillDto(): ScheduleBackfillTickDto = ScheduleBackfillTickDto(
    scheduleId = scheduleId.value,
    workflowId = workflowId.value,
    scheduledAt = scheduledAt.toString(),
)

/**
 * The schedule backfill admin route mounted under [basePath] when `admin { ... }`
 * is enabled (issue #292), beside the other schedule routes:
 *
 * - `POST {basePath}/schedules/{scheduleId}/backfill?from=&to=[&maxWindow=&maxTicks=]` —
 *   claims the schedule's historical ticks in the inclusive `[from, to]` window via
 *   [ScheduleJournal.backfillSchedule] and answers `200` with the claimed ticks as a
 *   JSON array of [ScheduleBackfillTickDto]. An already-started tick is not re-claimed —
 *   the journal's insert-if-absent workflow-id guard deduplicates, so a retried request
 *   is safe.
 *
 * Status codes, mirroring the retention routes' conventions: `501` without the
 * [ScheduleJournal] capability (before any parse — the capability-first order the run
 * listing uses); `400` for an invalid request shape or window — `from`/`to` are
 * required ISO-8601 instants, `maxWindow` an optional ISO-8601 duration override and
 * `maxTicks` a positive-integer override of [BackfillBounds]' defaults — with the
 * window checks (`from` after `to`, span over `maxWindow`) refused **before the
 * journal is consulted**, mirroring `ScheduleOpsEvaluator.ticksInWindow`'s fail-fast;
 * `404` for an unknown id. The journal re-checks the whole window before its first
 * insert (the `maxTicks` arm needs the persisted spec), so every `400` leaves zero
 * workflow headers behind — pinned by the spec's real-backend zero-side-effects case;
 * the journal's own `IllegalArgumentException` maps to the same `400` rather than
 * escaping as a `500`.
 */
internal fun Route.suspendoScheduleBackfillAdminRoutes(basePath: String, schedules: ScheduleJournal?) {
    route(basePath) {
        post("/schedules/{scheduleId}/backfill") {
            call.handleScheduleBackfill(schedules)
        }
    }
}

/**
 * Serves one backfill request (see [suspendoScheduleBackfillAdminRoutes]): the
 * request shape and window are validated before the journal is consulted
 * ([resolveBackfillRequest], answering `400` with the failure's reason), the
 * `404` lookup runs before the claim, and the claim answers `200` with the
 * claimed ticks.
 */
private suspend fun ApplicationCall.handleScheduleBackfill(schedules: ScheduleJournal?) {
    val claimed = when {
        schedules == null -> {
            respond(
                HttpStatusCode.NotImplemented,
                AdminErrorDto("journal does not implement dev.suspendo.core.ScheduleJournal — schedule backfill is unavailable"),
            )
            null
        }
        else -> resolveBackfillRequest().fold(
            onSuccess = { window ->
                val rawId = parameters["scheduleId"].orEmpty()
                val id = ScheduleId(rawId)
                if (schedules.lookupSchedule(id) == null) {
                    respond(HttpStatusCode.NotFound, AdminErrorDto("no schedule with id '$rawId'"))
                    null
                } else {
                    claimBackfillTicks(schedules, id, window)
                }
            },
            onFailure = { cause ->
                respond(HttpStatusCode.BadRequest, AdminErrorDto(cause.message ?: "invalid backfill request"))
                null
            },
        )
    }
    claimed?.let { respond(HttpStatusCode.OK, it.map { tick -> tick.toBackfillDto() }) }
}

/**
 * Claims the window's ticks on the known schedule. The journal validates the whole
 * window fail-fast before writing any rows (its KDoc), so a refused window cannot
 * leave headers behind — the remaining `maxTicks` arm (which needs the persisted
 * spec) surfaces as `400` with the journal's own reason instead of a `500`.
 */
private suspend fun ApplicationCall.claimBackfillTicks(
    schedules: ScheduleJournal,
    id: ScheduleId,
    window: ScheduleBackfillWindow,
): List<ClaimedSchedule>? = try {
    schedules.backfillSchedule(id, window.from, window.to, window.bounds)
} catch (e: IllegalArgumentException) {
    respond(HttpStatusCode.BadRequest, AdminErrorDto(e.message ?: "invalid backfill window"))
    null
}

/** Parsed and validated backfill request window (see [resolveBackfillRequest]). */
private data class ScheduleBackfillWindow(val from: Instant, val to: Instant, val bounds: BackfillBounds)

/**
 * Parses and validates the whole request shape before the journal is consulted,
 * in the evaluator's fail-fast order: required `from`/`to` ISO-8601 instants,
 * the optional `maxWindow` / `maxTicks` [BackfillBounds] overrides, then the
 * window checks `from` must not be after `to` and the span must not exceed
 * `maxWindow` — each failure carrying the operator-facing reason (the
 * evaluator's exact message texts for the window checks).
 */
private suspend fun ApplicationCall.resolveBackfillRequest(): Result<ScheduleBackfillWindow> =
    parseInstant("from", request.queryParameters["from"]).mapCatching { from ->
        val to = parseInstant("to", request.queryParameters["to"]).getOrThrow()
        val bounds = parseBackfillBounds(
            request.queryParameters["maxWindow"],
            request.queryParameters["maxTicks"],
        ).getOrThrow()
        validateBackfillWindow(from, to, bounds).getOrThrow()
    }

/**
 * Parses one required instant query parameter value — the retention routes'
 * parse conventions: the failure's message is the operator-facing `400` reason.
 */
private fun parseInstant(name: String, raw: String?): Result<Instant> = when {
    raw.isNullOrBlank() ->
        Result.failure(
            IllegalArgumentException(
                "missing required query parameter '$name' — an ISO-8601 instant, e.g. $name=2026-01-01T00:00:00Z",
            ),
        )
    else -> runCatching { Instant.parse(raw) }.fold(
        onSuccess = { Result.success(it) },
        onFailure = { cause ->
            Result.failure(
                IllegalArgumentException("invalid $name '$raw' — expected an ISO-8601 instant (${cause.message})"),
            )
        },
    )
}

/**
 * Parses the optional `maxWindow` (an ISO-8601 duration, `java.time.Duration.parse`)
 * and `maxTicks` (a positive integer) overrides of [BackfillBounds]' defaults; the
 * bounds construction itself refuses non-positive values with the data class's own
 * fail-fast message.
 */
private fun parseBackfillBounds(rawMaxWindow: String?, rawMaxTicks: String?): Result<BackfillBounds> {
    val maxWindow: Result<Duration> = when {
        rawMaxWindow.isNullOrBlank() -> Result.success(BackfillBounds.DEFAULT.maxWindow)
        else -> runCatching { Duration.parse(rawMaxWindow) }.fold(
            onSuccess = { parsed ->
                if (parsed.isPositive) {
                    Result.success(parsed)
                } else {
                    Result.failure(IllegalArgumentException("invalid maxWindow '$rawMaxWindow' — must be positive"))
                }
            },
            onFailure = { cause ->
                Result.failure(
                    IllegalArgumentException(
                        "invalid maxWindow '$rawMaxWindow' — expected an ISO-8601 duration, e.g. maxWindow=P31D (${cause.message})",
                    ),
                )
            },
        )
    }
    val maxTicks: Result<Int> = when {
        rawMaxTicks.isNullOrBlank() -> Result.success(BackfillBounds.DEFAULT.maxTicks)
        else -> {
            val parsed = rawMaxTicks.toIntOrNull()
            if (parsed != null && parsed > 0) {
                Result.success(parsed)
            } else {
                Result.failure(IllegalArgumentException("invalid maxTicks '$rawMaxTicks' — expected a positive integer"))
            }
        }
    }
    return maxWindow.mapCatching { window ->
        BackfillBounds(maxWindow = window, maxTicks = maxTicks.getOrThrow())
    }
}

/**
 * The evaluator's own fail-fast, verbatim: `from` must not be after `to` and the
 * span must not exceed `maxWindow` — refused before any journal call.
 */
private fun validateBackfillWindow(from: Instant, to: Instant, bounds: BackfillBounds): Result<ScheduleBackfillWindow> =
    when {
        from.isAfter(to) -> Result.failure(
            IllegalArgumentException("backfill 'from' ($from) must not be after 'to' ($to)"),
        )
        else -> {
            val span = Duration.between(from, to)
            if (span > bounds.maxWindow) {
                Result.failure(
                    IllegalArgumentException("backfill window [$from, $to] ($span) exceeds maxWindow (${bounds.maxWindow})"),
                )
            } else {
                Result.success(ScheduleBackfillWindow(from, to, bounds))
            }
        }
    }
