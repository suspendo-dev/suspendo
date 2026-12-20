package dev.suspendo.ktor

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.PruneResult
import dev.suspendo.core.RetentionOps
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.Duration

/** Hard cap for the `batchSize` query parameter of `POST {basePath}/retention/prune` (issue #120). */
internal const val RETENTION_PRUNE_MAX_BATCH_SIZE: Int = 1000

/** JSON wire format of the dry run: how many terminal runs `retention` would prune right now (D20). */
@Serializable
internal data class RetentionCountDto(val prunable: Int)

/** JSON wire format of one bounded prune's honest per-table outcome (`PruneResult`, D20). */
@Serializable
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

/**
 * Retention operator admin routes mounted under [basePath] when `admin { ... }`
 * is enabled (issue #120, D20), beside the run retry route:
 *
 * - `GET {basePath}/retention/count?retention=PT168H` — the dry run: the
 *   number of prunable terminal runs for the given ISO-8601 `retention`
 *   cutoff, from `RetentionOps.countPrunable` — **deletes nothing**;
 * - `POST {basePath}/retention/prune?retention=PT168H&batchSize=100` —
 *   executes exactly ONE bounded prune (`RetentionOps.prune`) and returns the
 *   per-table deleted counts; `batchSize` defaults to
 *   [DEFAULT_PRUNE_BATCH_SIZE] and is capped at
 *   [RETENTION_PRUNE_MAX_BATCH_SIZE].
 *
 * Status codes, mirroring the side-effect / queue admin routes: `200` on
 * success, `400` on a missing/invalid `retention` (an ISO-8601 duration,
 * parsed with `java.time.Duration.parse`) or `batchSize` (a positive integer),
 * `501` when the journal lacks the [RetentionOps] capability.
 */
internal fun Route.suspendoRetentionAdminRoutes(basePath: String, retentionOps: RetentionOps?) {
    route(basePath) {
        get("/retention/count") {
            if (retentionOps == null) {
                call.respondRetentionCapabilityMissing("retention count")
            } else {
                val retention = call.parseRetentionQuery() ?: return@get
                call.respond(HttpStatusCode.OK, RetentionCountDto(retentionOps.countPrunable(retention)))
            }
        }

        post("/retention/prune") {
            if (retentionOps == null) {
                call.respondRetentionCapabilityMissing("retention prune")
            } else {
                val retention = call.parseRetentionQuery() ?: return@post
                val batchSize = call.parseBatchSizeQuery() ?: return@post
                call.respond(HttpStatusCode.OK, retentionOps.prune(retention, batchSize).toDto())
            }
        }
    }
}

/**
 * Parses and validates the `retention` query parameter — the D20 cutoff — as
 * an ISO-8601 duration (`java.time.Duration.parse`); the failure's message is
 * the operator-facing `400` reason.
 */
private fun parseRetention(raw: String?): Result<Duration> = when {
    raw.isNullOrBlank() ->
        Result.failure(
            IllegalArgumentException(
                "missing required query parameter 'retention' — an ISO-8601 duration, e.g. retention=PT168H",
            ),
        )
    else -> runCatching { Duration.parse(raw) }.fold(
        onSuccess = { parsed ->
            if (parsed.isNegative) {
                Result.failure(IllegalArgumentException("invalid retention '$raw' — must not be negative"))
            } else {
                Result.success(parsed)
            }
        },
        onFailure = { cause ->
            Result.failure(
                IllegalArgumentException(
                    "invalid retention '$raw' — expected an ISO-8601 duration, e.g. PT168H (${cause.message})",
                ),
            )
        },
    )
}

/**
 * Reads the required `retention` query parameter; a missing, unparsable, or
 * negative value responds `400` and yields `null` ("already responded").
 */
private suspend fun ApplicationCall.parseRetentionQuery(): Duration? =
    parseRetention(request.queryParameters["retention"]).fold(
        onSuccess = { it },
        onFailure = { cause ->
            respond(HttpStatusCode.BadRequest, AdminErrorDto(cause.message ?: "invalid retention"))
            null
        },
    )

/**
 * Parses the optional `batchSize` query parameter of the prune route: absent
 * or blank means [DEFAULT_PRUNE_BATCH_SIZE_VALUE], a positive integer is
 * capped at [RETENTION_PRUNE_MAX_BATCH_SIZE], anything else is refused with
 * `400` and yields `null` ("already responded").
 */
private suspend fun ApplicationCall.parseBatchSizeQuery(): Int? {
    val raw = request.queryParameters["batchSize"]
    if (raw.isNullOrBlank()) return DEFAULT_PRUNE_BATCH_SIZE
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed <= 0) {
        respond(HttpStatusCode.BadRequest, AdminErrorDto("invalid batchSize '$raw' — expected a positive integer"))
        return null
    }
    return minOf(parsed, RETENTION_PRUNE_MAX_BATCH_SIZE)
}

/**
 * 501 with a clear reason: the journal lacks the [RetentionOps] capability
 * (issue #120).
 */
private suspend fun ApplicationCall.respondRetentionCapabilityMissing(feature: String) {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto("journal does not implement dev.suspendo.core.RetentionOps — $feature is unavailable"),
    )
}
