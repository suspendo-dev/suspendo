package dev.suspendo.console

import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters

/** Hard cap for the items view's `limit` — the queue-items admin route's cap (design notes D25). */
private const val ITEMS_MAX_LIMIT: Int = 500

/**
 * Item states on which `QueueJournal.deadLetterItem` is a documented no-op (D18):
 * refused up-front — like the admin route's 409 posture — instead of reporting a
 * silent no-op as an applied action.
 */
private val DEAD_LETTER_NO_OP_STATUSES: Set<QueueItemStatus> =
    setOf(QueueItemStatus.COMPLETED, QueueItemStatus.FAILED, QueueItemStatus.DEAD)

/** One registered queue's summary row — the admin queue listing's HTML sibling. */
internal data class QueueSummary(val name: String, val depth: Long, val dead: Long)

/** One items view's parsed query: the exact-status filter (`null` — all) and the backend-applied [limit]. */
internal data class ItemsQuery(val status: QueueItemStatus?, val limit: Int)

/**
 * The console's queues page (design notes D25 slice 4, issue #300): the
 * registered-spec list with depth/dead counts over `countQueueItems`, the
 * bounded items view over `listQueueItems` (status filter + limit applied by
 * the backend query), and requeue/dead-letter forms whose typed refusals
 * render as the flash. Registered under the `QueueJournal` capability gate;
 * the spec domain is [ConsoleConfig.queueSpecs].
 */
internal val consoleQueuesPage: ConsolePage = ConsolePage(
    id = "queues",
    title = "Queues",
    path = "queues",
    requiredCapability = QueueJournal::class,
    // The registry's capability gate guarantees the casts: these handlers only
    // run for a QueueJournal-capable journal.
    handle = { context ->
        val journal = checkNotNull(context.journal as? QueueJournal)
        val selected = request.queryParameters["queue"]
        if (selected.isNullOrBlank()) {
            respondSpecList(context, journal)
        } else {
            respondQueueItems(context, journal, selected)
        }
    },
    handlePost = { context ->
        val journal = checkNotNull(context.journal as? QueueJournal)
        handleQueueAction(context, journal)
    },
)

/** The registered-spec list: per-spec depth and dead counts, the admin queue listing's pulls. */
private suspend fun ApplicationCall.respondSpecList(context: ConsoleContext, journal: QueueJournal) {
    val summaries = context.queueSpecs.map { spec ->
        QueueSummary(
            name = spec.name,
            depth = journal.countQueueItems(spec.name, QueueItemStatus.PENDING),
            dead = journal.countQueueItems(spec.name, QueueItemStatus.DEAD),
        )
    }
    respondHtml { consoleLayout(context) { specListBody(context, summaries) } }
}

/** One queue's bounded items view; an unregistered name answers the not-found state. */
private suspend fun ApplicationCall.respondQueueItems(
    context: ConsoleContext,
    journal: QueueJournal,
    queueName: String,
) {
    if (context.queueSpecs.none { it.name == queueName }) {
        respondQueueProblem(context, HttpStatusCode.NotFound, "no queue '$queueName' registered on this host")
        return
    }
    val query = resolveItemsQuery(context) ?: return
    val items = journal.listQueueItems(queueName, query.status, query.limit)
    respondHtml { consoleLayout(context) { itemsBody(context, queueName, query, items) } }
}

/**
 * Parses the items view's query: a blank `status` means all statuses, a blank
 * `limit` means [ConsoleConfig.pageSize], a positive value is capped at
 * [ITEMS_MAX_LIMIT]. Returns `null` — "already answered" — after rendering the
 * 400 for a malformed value.
 */
private suspend fun ApplicationCall.resolveItemsQuery(context: ConsoleContext): ItemsQuery? {
    val rawStatus = request.queryParameters["status"].orEmpty()
    val rawLimit = request.queryParameters["limit"].orEmpty()
    val status = QueueItemStatus.entries.firstOrNull { it.name == rawStatus }
    val limit = rawLimit.toIntOrNull()
    val problem = when {
        rawStatus.isNotBlank() && status == null ->
            "invalid status '$rawStatus' — expected one of ${QueueItemStatus.entries.joinToString()}"
        rawLimit.isNotBlank() && (limit == null || limit <= 0) ->
            "invalid limit '$rawLimit' — expected a positive integer"
        else -> null
    } ?: return ItemsQuery(status, minOf(limit ?: context.pageSize, ITEMS_MAX_LIMIT))
    respondQueueProblem(context, HttpStatusCode.BadRequest, problem)
    return null
}

/** A refusal state rendered inside the layout: the unregistered queue (404), the malformed query (400). */
private suspend fun ApplicationCall.respondQueueProblem(
    context: ConsoleContext,
    status: HttpStatusCode,
    message: String,
) {
    respondHtml(status) { consoleLayout(context) { queueNoticeBody(message) } }
}

/**
 * Applies one item action form; answers 303 back to the queue's items view with
 * the outcome — the typed refusals included — as the flash (post/redirect/get).
 * An unregistered queue renders the not-found state; a malformed item id
 * redirects back with the refusal, like the admin route's 400 wording.
 */
private suspend fun ApplicationCall.handleQueueAction(context: ConsoleContext, journal: QueueJournal) {
    val form = receiveParameters()
    val queueName = form["queue"].orEmpty()
    if (context.queueSpecs.none { it.name == queueName }) {
        respondQueueProblem(context, HttpStatusCode.NotFound, "no queue '$queueName' registered on this host")
        return
    }
    val target = itemsHref(context, queueName)
    val rawId = form["itemId"].orEmpty()
    val itemId = rawId.toLongOrNull()?.takeIf { it > 0 }
    if (itemId == null) {
        respondSeeOther(target, flash = "invalid queue item id '$rawId' — expected a positive integer")
        return
    }
    val flash = when (form["action"]) {
        "requeue" -> requeueOutcome(journal, QueueItemId(itemId))
        "dead-letter" -> deadLetterOutcome(journal, QueueItemId(itemId))
        else -> "unsupported queue action '${form["action"].orEmpty()}'"
    }
    respondSeeOther(target, flash = flash)
}

/** Maps `requeueItem`'s typed outcomes 1:1 onto the operator's flash message (the admin route's mapping). */
private suspend fun requeueOutcome(journal: QueueJournal, itemId: QueueItemId): String =
    when (journal.requeueItem(itemId)) {
        RequeueResult.REQUEUED -> "queue item '$itemId' requeued"
        RequeueResult.NOT_FOUND -> "no queue item '$itemId'"
        RequeueResult.NOT_TERMINAL -> "queue item '$itemId' is not in a requeueable terminal state (FAILED or DEAD)"
    }

/**
 * Applies `deadLetterItem` behind the admin route's no-op guard: the row is
 * read first, so an unknown id and an already-terminal item render their
 * refusals instead of a silent no-op posing as an applied action.
 */
private suspend fun deadLetterOutcome(journal: QueueJournal, itemId: QueueItemId): String {
    val record = journal.getQueueItem(itemId) ?: return "no queue item '$itemId'"
    if (record.status in DEAD_LETTER_NO_OP_STATUSES) {
        return "queue item '$itemId' is already ${record.status.name} — dead-letter is a no-op"
    }
    journal.deadLetterItem(itemId)
    return "queue item '$itemId' dead-lettered"
}
