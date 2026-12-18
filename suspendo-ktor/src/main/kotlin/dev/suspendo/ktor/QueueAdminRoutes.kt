package dev.suspendo.ktor

import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RequeueResult
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

/** Default page size for `GET {basePath}/queues/{queueName}/items` when no `limit` is given (issue #124). */
internal const val QUEUE_ITEMS_DEFAULT_LIMIT: Int = 50

/** Hard cap for the `limit` query parameter of the item listing (issue #124). */
internal const val QUEUE_ITEMS_MAX_LIMIT: Int = 500

/**
 * Item states on which `QueueJournal.deadLetterItem` is a documented no-op (D18):
 * the route refuses them up-front with `409` instead of reporting a silent no-op
 * as an accepted action.
 */
private val DEAD_LETTER_NO_OP_STATUSES: Set<QueueItemStatus> =
    setOf(QueueItemStatus.COMPLETED, QueueItemStatus.FAILED, QueueItemStatus.DEAD)

/** JSON wire format of one registered queue's operator counts (`GET {basePath}/queues`, issue #124). */
@Serializable
internal data class QueueSummaryDto(
    val name: String,
    val depth: Long,
    val dead: Long,
    val paused: Boolean,
)

/** JSON wire format of a persisted queue item (`GET {basePath}/queues/{queueName}/items`, issue #124). */
@Serializable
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

/** JSON body of an accepted queue item operator action (`POST .../requeue` or `POST .../dead-letter`). */
@Serializable
internal data class QueueItemActionDto(
    val itemId: Long,
    val queueName: String,
    val action: String,
    val status: String,
)

/** JSON body of an accepted queue-level pause action (`POST .../pause` or `POST .../resume`, issue #291). */
@Serializable
internal data class QueuePauseActionDto(
    val queueName: String,
    val action: String,
    val status: String,
)

/**
 * Flattens a journal [QueueItemRecord] to its admin wire format (see [QueueItemDto]):
 * [itemId][QueueItemRecord.itemId] and [workflowId][QueueItemRecord.workflowId] reduce
 * to their raw values, the [status][QueueItemRecord.status] renders as its enum name,
 * and the instants render as ISO-8601 strings (absent as `null`), matching the other
 * admin DTOs.
 */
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
 * Queue operator admin routes mounted under [basePath] when `admin { ... }` is enabled
 * (issue #124):
 *
 * - `GET {basePath}/queues` — the host's registered [QueueSpec]s with PENDING `depth`,
 *   `dead` counts, and the pause gate's `paused` flag from `isQueuePaused` (200 / 501);
 * - `GET {basePath}/queues/{queueName}/items?status=&limit=` — bounded item listing from
 *   `listQueueItems`, `limit` defaulting to 50 and capped at 500 — the resolved `limit`
 *   is passed down and applied by the journal's backend query, never by `take()` on an
 *   unbounded result (issue #136) (200 / 400 / 404 / 501);
 * - `POST {basePath}/queues/{queueName}/items/{itemId}/requeue` — maps `requeueItem`
 *   1:1 (202 REQUEUED / 404 NOT_FOUND / 409 NOT_TERMINAL);
 * - `POST {basePath}/queues/{queueName}/items/{itemId}/dead-letter` — applies
 *   `deadLetterItem` (202 / 404 unknown item / 409 already-terminal no-op);
 * - `POST {basePath}/queues/{queueName}/pause` — the issue-#291 dispatch gate:
 *   maps `pauseQueue` (202 / 404, the schedule-action mapping minus its conflict arm —
 *   pausing an already-paused queue is an idempotent 202);
 * - `POST {basePath}/queues/{queueName}/resume` — the gate's release, mapping
 *   `resumeQueue` (202 / 404).
 *
 * 501 (Not Implemented) — the bound journal lacks the [QueueJournal] capability,
 * mirroring the side-effect and schedule admin routes.
 */
internal fun Route.suspendoQueueAdminRoutes(
    basePath: String,
    queueJournal: QueueJournal?,
    specs: List<QueueSpec<*>>,
) {
    route(basePath) {
        get("/queues") {
            if (queueJournal == null) {
                call.respondQueueCapabilityMissing("queue listing")
            } else {
                val summaries = specs.map { spec ->
                    QueueSummaryDto(
                        name = spec.name,
                        depth = queueJournal.countQueueItems(spec.name, QueueItemStatus.PENDING),
                        dead = queueJournal.countQueueItems(spec.name, QueueItemStatus.DEAD),
                        paused = queueJournal.isQueuePaused(spec.name),
                    )
                }
                call.respond(HttpStatusCode.OK, summaries)
            }
        }

        get("/queues/{queueName}/items") {
            call.handleQueueItemList(queueJournal, specs)
        }

        post("/queues/{queueName}/items/{itemId}/requeue") {
            call.handleQueueItemRequeue(queueJournal)
        }

        post("/queues/{queueName}/items/{itemId}/dead-letter") {
            call.handleQueueItemDeadLetter(queueJournal)
        }

        post("/queues/{queueName}/pause") {
            call.handleQueuePauseAction(queueJournal, specs, action = "pause") { pauseQueue(it) }
        }

        post("/queues/{queueName}/resume") {
            call.handleQueuePauseAction(queueJournal, specs, action = "resume") { resumeQueue(it) }
        }
    }
}

/**
 * Serves the bounded item listing for one registered queue: the `status` query
 * parameter filters by exact [QueueItemStatus] name (absent — all statuses), and
 * `limit` defaults to [QUEUE_ITEMS_DEFAULT_LIMIT] and is capped at
 * [QUEUE_ITEMS_MAX_LIMIT]; unknown queues and invalid parameters are refused
 * before the journal is consulted. The resolved `limit` is handed to
 * [QueueJournal.listQueueItems], which applies it inside the backend query
 * (issue #136).
 */
private suspend fun ApplicationCall.handleQueueItemList(
    queueJournal: QueueJournal?,
    specs: List<QueueSpec<*>>,
) {
    if (queueJournal == null) {
        respondQueueCapabilityMissing("queue item listing")
        return
    }
    val queueName = parameters["queueName"].orEmpty()
    if (specs.none { it.name == queueName }) {
        respond(HttpStatusCode.NotFound, AdminErrorDto("no queue '$queueName' registered on this host"))
        return
    }
    val (status, limit) = resolveQueueItemQuery() ?: return
    // The limit is applied by the journal's backend query (`LIMIT ?`, issue #136) — the
    // route never materializes an unbounded listing only to trim it with `take(limit)`.
    val items = queueJournal.listQueueItems(queueName, status, limit)
    respond(HttpStatusCode.OK, items.map { it.toDto() })
}

/**
 * Maps `requeueItem` 1:1 onto the response: `202` on [RequeueResult.REQUEUED],
 * `404` on [RequeueResult.NOT_FOUND], `409` on [RequeueResult.NOT_TERMINAL]
 * (only `FAILED` and `DEAD` items are requeueable — D18).
 */
private suspend fun ApplicationCall.handleQueueItemRequeue(queueJournal: QueueJournal?) {
    if (queueJournal == null) {
        respondQueueCapabilityMissing("queue requeue")
        return
    }
    val itemId = parseQueueItemId() ?: return
    val queueName = parameters["queueName"].orEmpty()
    when (queueJournal.requeueItem(QueueItemId(itemId))) {
        RequeueResult.REQUEUED -> respond(
            HttpStatusCode.Accepted,
            QueueItemActionDto(itemId = itemId, queueName = queueName, action = "requeue", status = "requeued"),
        )
        RequeueResult.NOT_FOUND -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no queue item '$itemId'"),
        )
        RequeueResult.NOT_TERMINAL -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("queue item '$itemId' is not in a requeueable terminal state (FAILED or DEAD)"),
        )
    }
}

/**
 * Applies `deadLetterItem` to one item. The journal operation returns nothing and is
 * a documented no-op on already-terminal rows (COMPLETED / FAILED / DEAD), so the
 * current row is read first: a terminal item is refused with `409` — reporting the
 * silent no-op as an accepted action would mislead the operator — and an unknown id
 * with `404`. The subsequent `deadLetterItem` stays no-op-safe if the row transitions
 * between the read and the write.
 */
private suspend fun ApplicationCall.handleQueueItemDeadLetter(queueJournal: QueueJournal?) {
    if (queueJournal == null) {
        respondQueueCapabilityMissing("queue dead-letter")
        return
    }
    val itemId = parseQueueItemId() ?: return
    val queueName = parameters["queueName"].orEmpty()
    val record = queueJournal.getQueueItem(QueueItemId(itemId))
    when {
        record == null -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no queue item '$itemId'"),
        )
        record.status in DEAD_LETTER_NO_OP_STATUSES -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("queue item '$itemId' is already ${record.status.name} — dead-letter is a no-op"),
        )
        else -> {
            queueJournal.deadLetterItem(QueueItemId(itemId))
            respond(
                HttpStatusCode.Accepted,
                QueueItemActionDto(itemId = itemId, queueName = queueName, action = "dead-letter", status = "dead"),
            )
        }
    }
}

/**
 * Serves one queue-level pause action (issue #291) with the schedule-action
 * mapping: `501` without the [QueueJournal] capability, `404` for a queue not
 * registered on this host (the same rule as the item listing — the check runs
 * before the journal is consulted), `202` on the applied write, and `404` again
 * when the journal itself holds no trace of the queue (a host registration no
 * journal row backs — e.g. a second host whose store never saw the queue).
 * The journal's pause/resume is idempotent, so there is no conflict arm: a
 * pause of an already-paused queue is an accepted `202`, like the schedule
 * routes' transition arms collapsed into one.
 */
// LongParameterList: the schedule-action handler's shape — capability, host specs,
// the action verb, and the journal operation it maps.
@Suppress("LongParameterList")
private suspend fun ApplicationCall.handleQueuePauseAction(
    queueJournal: QueueJournal?,
    specs: List<QueueSpec<*>>,
    action: String,
    op: suspend QueueJournal.(String) -> Boolean,
) {
    if (queueJournal == null) {
        respondQueueCapabilityMissing("queue $action")
        return
    }
    val queueName = parameters["queueName"].orEmpty()
    if (specs.none { it.name == queueName }) {
        respond(HttpStatusCode.NotFound, AdminErrorDto("no queue '$queueName' registered on this host"))
        return
    }
    if (queueJournal.op(queueName)) {
        respond(
            HttpStatusCode.Accepted,
            QueuePauseActionDto(
                queueName = queueName,
                action = action,
                status = if (action == "pause") "paused" else "active",
            ),
        )
    } else {
        respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no queue '$queueName' known to this journal"),
        )
    }
}

/**
 * Parses the `{itemId}` path segment as a positive [QueueItemId] value; anything
 * else is refused with `400` (the same bad-request treatment as the listing's
 * invalid `status` / `limit` parameters). Returns `null` when the response was
 * already sent.
 */
private suspend fun ApplicationCall.parseQueueItemId(): Long? {
    val raw = parameters["itemId"].orEmpty()
    val parsed = raw.toLongOrNull()
    if (parsed == null || parsed <= 0L) {
        respond(HttpStatusCode.BadRequest, AdminErrorDto("invalid queue item id '$raw' — expected a positive integer"))
        return null
    }
    return parsed
}

/**
 * Parsed `status` / `limit` query of the item listing (see [resolveQueueItemQuery]).
 */
private data class QueueItemQuery(val status: QueueItemStatus?, val limit: Int)

/**
 * Parses the listing query parameters: an absent or blank `status` means "all statuses"
 * (null filter) — deliberately distinct from an invalid value, which responds `400` and
 * yields `null` ("already responded"); `limit` defaults to [QUEUE_ITEMS_DEFAULT_LIMIT]
 * and a positive value is capped at [QUEUE_ITEMS_MAX_LIMIT].
 */
private suspend fun ApplicationCall.resolveQueueItemQuery(): QueueItemQuery? {
    val rawStatus = request.queryParameters["status"]
    val status = if (rawStatus.isNullOrBlank()) {
        null
    } else {
        val parsed = QueueItemStatus.entries.firstOrNull { it.name == rawStatus }
        if (parsed == null) {
            respond(
                HttpStatusCode.BadRequest,
                AdminErrorDto("invalid status '$rawStatus' — expected one of ${QueueItemStatus.entries.joinToString()}"),
            )
            return null
        }
        parsed
    }
    val rawLimit = request.queryParameters["limit"]
    val limit = if (rawLimit.isNullOrBlank()) {
        QUEUE_ITEMS_DEFAULT_LIMIT
    } else {
        val parsedLimit = rawLimit.toIntOrNull()
        if (parsedLimit == null || parsedLimit <= 0) {
            respond(HttpStatusCode.BadRequest, AdminErrorDto("invalid limit '$rawLimit' — expected a positive integer"))
            return null
        }
        minOf(parsedLimit, QUEUE_ITEMS_MAX_LIMIT)
    }
    return QueueItemQuery(status, limit)
}

/**
 * 501 with a clear reason: the journal lacks the [QueueJournal] capability
 * (issue #124).
 */
private suspend fun ApplicationCall.respondQueueCapabilityMissing(feature: String) {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto("journal does not implement dev.suspendo.core.QueueJournal — $feature is unavailable"),
    )
}
