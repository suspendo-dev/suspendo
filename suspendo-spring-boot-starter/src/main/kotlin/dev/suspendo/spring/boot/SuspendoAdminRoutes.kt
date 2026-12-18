package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.runBlocking
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.RouterFunctions
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

/**
 * 501 reason for the run listing / run detail endpoints: the bound journal
 * lacks the [RunListing] capability (issue #293) — verbatim as the Ktor
 * route.
 */
private const val RUN_LISTING_UNAVAILABLE =
    "journal does not implement the dev.suspendo.core.RunListing capability — run listing is unavailable"

/** 501 reason for the snapshot endpoint: the journal lacks [RunQuery] (D24), verbatim as the Ktor route. */
private const val RUN_QUERY_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.RunQuery — run snapshot is unavailable"

/** 501 reason for `GET {basePath}/queues`, verbatim as the Ktor queue route. */
private const val QUEUE_LISTING_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.QueueJournal — queue listing is unavailable"

/** 501 reason for the item listing, verbatim as the Ktor queue route. */
private const val QUEUE_ITEM_LISTING_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.QueueJournal — queue item listing is unavailable"

/** 501 reason for the retention dry run, verbatim as the Ktor retention route. */
private const val RETENTION_COUNT_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.RetentionOps — retention count is unavailable"

/**
 * The read-only Boot admin endpoints (issue #293) — the Spring Boot
 * counterpart of the Ktor `admin { ... }` routes, served as one functional
 * MVC [RouterFunction] the application's own dispatcher renders (the write
 * endpoints, issue #294, live in [SuspendoAdminWriteRoutes]; the
 * autoconfiguration composes the two routers into the single gated bean):
 *
 * - `GET {basePath}/runs` — every listed run as a JSON array of
 *   [RunSummaryDto], in the journal's deterministic [RunListing] order;
 * - `GET {basePath}/runs/{workflowId}` — one run, or 404 when no listed run
 *   carries that id;
 * - `GET {basePath}/runs/{workflowId}/snapshot` — the journal's per-run
 *   [dev.suspendo.core.RunSnapshot] (`Suspendo.queryRun`'s answer), 404 when
 *   the id was never started, 501 when the journal lacks [RunQuery] (D24);
 * - `GET {basePath}/queues` — the host's registered [QueueSpec]s with
 *   PENDING `depth` and `dead` counts from `countQueueItems` (200 / 501);
 * - `GET {basePath}/queues/{queueName}/items?status=&limit=` — bounded item
 *   listing from `listQueueItems`, `limit` defaulting to 50 and capped at
 *   500 — the Ktor constants — the resolved limit passed down and applied by
 *   the journal's backend query, never by `take()` on an unbounded result
 *   (issue #136) (200 / 400 / 404 / 501);
 * - `GET {basePath}/retention/count?retention=` — the D20 dry run:
 *   how many terminal runs `retention` would prune right now — **deletes
 *   nothing** (200 / 400 / 501).
 *
 * Capabilities are bound exactly as `SuspendoPlugin.kt` binds them
 * (`journal as? RunListing` / `RunQuery` / `QueueJournal` / `RetentionOps`):
 * each absent capability keeps its endpoints answering 501 with a reason
 * naming the missing interface while the others serve — SQLite, which
 * implements [RunQuery] but no [RunListing], answers the listing 501 while
 * the snapshot still serves. JSON rendering is the application's own
 * Jackson: the DTOs are plain data classes in the Ktor wire conventions
 * (workflow id flattened, enums as names, instants ISO-8601, absent as
 * `null`), and the error bodies are `{"error": ...}` with the same message
 * texts.
 */
internal class SuspendoAdminRoutes(
    private val basePath: String,
    private val journal: Journal,
    private val queueSpecs: List<QueueSpec<*>>,
) {

    /** The journal's [RunListing] capability, `null` when absent (see the class KDoc). */
    private val listing: RunListing? = journal as? RunListing

    /** The journal's [RunQuery] capability, `null` when absent (see the class KDoc). */
    private val query: RunQuery? = journal as? RunQuery

    /** The journal's [QueueJournal] capability, `null` when absent (see the class KDoc). */
    private val queueJournal: QueueJournal? = journal as? QueueJournal

    /** The journal's [RetentionOps] capability, `null` when absent (see the class KDoc). */
    private val retentionOps: RetentionOps? = journal as? RetentionOps

    /**
     * The [RouterFunction] the autoconfiguration registers under
     * [basePath]. Read-only by construction: every route is a `GET`, and
     * the handlers only call the journals' read operations.
     */
    internal fun router(): RouterFunction<ServerResponse> = RouterFunctions.route()
        .GET("$basePath/runs") { listRuns() }
        .GET("$basePath/runs/{workflowId}") { request -> getRun(request) }
        .GET("$basePath/runs/{workflowId}/snapshot") { request -> runSnapshot(request) }
        .GET("$basePath/queues") { listQueues() }
        .GET("$basePath/queues/{queueName}/items") { request -> listQueueItems(request) }
        .GET("$basePath/retention/count") { request -> retentionCount(request) }
        .build()

    private fun listRuns(): ServerResponse {
        val listing = this.listing ?: return respondCapabilityMissing(RUN_LISTING_UNAVAILABLE)
        return ServerResponse.ok().body(runBlocking { listing.runs().map { it.toDto() } })
    }

    private fun getRun(request: ServerRequest): ServerResponse {
        val listing = this.listing ?: return respondCapabilityMissing(RUN_LISTING_UNAVAILABLE)
        val workflowId = request.pathVariable("workflowId")
        val run = runBlocking { listing.runs() }.firstOrNull { it.workflowId.value == workflowId }
        return when {
            run == null -> respondNotFound("no run with workflow id '$workflowId'")
            else -> ServerResponse.ok().body(run.toDto())
        }
    }

    private fun runSnapshot(request: ServerRequest): ServerResponse {
        val query = this.query ?: return respondCapabilityMissing(RUN_QUERY_UNAVAILABLE)
        val workflowId = request.pathVariable("workflowId")
        val snapshot = runBlocking { query.queryRun(WorkflowId(workflowId)) }
        return when {
            snapshot == null -> respondNotFound("no run with workflow id '$workflowId'")
            else -> ServerResponse.ok().body(snapshot.toDto())
        }
    }

    private fun listQueues(): ServerResponse {
        val queueJournal = this.queueJournal ?: return respondCapabilityMissing(QUEUE_LISTING_UNAVAILABLE)
        val summaries = queueSpecs.map { spec ->
            QueueSummaryDto(
                name = spec.name,
                depth = runBlocking { queueJournal.countQueueItems(spec.name, QueueItemStatus.PENDING) },
                dead = runBlocking { queueJournal.countQueueItems(spec.name, QueueItemStatus.DEAD) },
            )
        }
        return ServerResponse.ok().body(summaries)
    }

    private fun listQueueItems(request: ServerRequest): ServerResponse {
        val queueJournal = this.queueJournal ?: return respondCapabilityMissing(QUEUE_ITEM_LISTING_UNAVAILABLE)
        val queueName = request.pathVariable("queueName")
        if (queueSpecs.none { it.name == queueName }) {
            return respondNotFound("no queue '$queueName' registered on this host")
        }
        return parseQueueItemQuery(request).fold(
            onFailure = { cause -> respondBadRequest(cause.message ?: "invalid queue item query") },
            onSuccess = { (status, limit) ->
                // The limit is applied by the journal's backend query (`LIMIT ?`,
                // issue #136) — the endpoint never materializes an unbounded listing
                // only to trim it with `take(limit)`.
                ServerResponse.ok().body(
                    runBlocking { queueJournal.listQueueItems(queueName, status, limit) }.map { it.toDto() },
                )
            },
        )
    }

    private fun retentionCount(request: ServerRequest): ServerResponse {
        val retentionOps = this.retentionOps ?: return respondCapabilityMissing(RETENTION_COUNT_UNAVAILABLE)
        return parseRetention(request.param("retention").orElse(null)).fold(
            onSuccess = { retention ->
                ServerResponse.ok().body(RetentionCountDto(runBlocking { retentionOps.countPrunable(retention) }))
            },
            onFailure = { cause -> respondBadRequest(cause.message ?: "invalid retention") },
        )
    }
}
