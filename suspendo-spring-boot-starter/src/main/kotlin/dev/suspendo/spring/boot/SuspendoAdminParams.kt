package dev.suspendo.spring.boot

import dev.suspendo.core.QueueItemStatus
import java.time.Duration
import org.springframework.http.HttpStatus
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

/** Default page size for `GET {basePath}/queues/{queueName}/items` when no `limit` is given (issue #124). */
internal const val QUEUE_ITEMS_DEFAULT_LIMIT: Int = 50

/** Hard cap for the `limit` query parameter of the item listing (issue #124). */
internal const val QUEUE_ITEMS_MAX_LIMIT: Int = 500

/** The [QueueItemStatus] names an invalid `status` parameter is refused with, verbatim as the Ktor route. */
internal val QUEUE_ITEM_STATUS_NAMES: String = QueueItemStatus.entries.joinToString()

/**
 * Non-2xx JSON error responses of the Boot admin endpoints (issue #293),
 * rendered as [AdminErrorDto] — the same single-`error`-field shape the Ktor
 * admin routes answer with.
 */
internal fun respondBadRequest(error: String): ServerResponse =
    ServerResponse.status(HttpStatus.BAD_REQUEST).body(AdminErrorDto(error))

/** `404` with a human-readable reason (see [respondBadRequest]). */
internal fun respondNotFound(error: String): ServerResponse =
    ServerResponse.status(HttpStatus.NOT_FOUND).body(AdminErrorDto(error))

/**
 * `501` with a clear reason (see [respondBadRequest]): the bound journal
 * lacks the required capability — every message names the missing
 * interface, exactly as the Ktor routes do.
 */
internal fun respondCapabilityMissing(error: String): ServerResponse =
    ServerResponse.status(HttpStatus.NOT_IMPLEMENTED).body(AdminErrorDto(error))

/** Parsed `status` / `limit` query of the item listing (see [parseQueueItemQuery]). */
internal data class QueueItemQuery(val status: QueueItemStatus?, val limit: Int)

/**
 * Parses the listing query parameters (issue #293), with the Ktor route's
 * exact semantics and message texts: an absent or blank `status` means "all
 * statuses" (null filter) — deliberately distinct from an unknown value,
 * which fails the parse and renders `400`; `limit` defaults to
 * [QUEUE_ITEMS_DEFAULT_LIMIT] and a positive value is capped at
 * [QUEUE_ITEMS_MAX_LIMIT]. The resolved `limit` is handed to
 * [dev.suspendo.core.QueueJournal.listQueueItems], which applies it inside
 * the backend query (issue #136).
 */
internal fun parseQueueItemQuery(request: ServerRequest): Result<QueueItemQuery> {
    val rawStatus = request.param("status").orElse(null)
    val status = if (rawStatus.isNullOrBlank()) {
        null
    } else {
        QueueItemStatus.entries.firstOrNull { it.name == rawStatus }
            ?: return Result.failure(
                IllegalArgumentException("invalid status '$rawStatus' — expected one of $QUEUE_ITEM_STATUS_NAMES"),
            )
    }
    val rawLimit = request.param("limit").orElse(null)
    val limit = if (rawLimit.isNullOrBlank()) {
        QUEUE_ITEMS_DEFAULT_LIMIT
    } else {
        rawLimit.toIntOrNull()?.takeIf { it > 0 }?.let { minOf(it, QUEUE_ITEMS_MAX_LIMIT) }
            ?: return Result.failure(IllegalArgumentException("invalid limit '$rawLimit' — expected a positive integer"))
    }
    return Result.success(QueueItemQuery(status, limit))
}

/**
 * Parses and validates the `retention` query parameter — the D20 cutoff — as
 * an ISO-8601 duration (`java.time.Duration.parse`), with the Ktor route's
 * exact message texts; the failure's message is the operator-facing `400`
 * reason.
 */
internal fun parseRetention(raw: String?): Result<Duration> = when {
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
