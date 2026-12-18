package dev.suspendo.spring.boot

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.runBlocking
import org.springframework.http.HttpStatus
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.RouterFunctions
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

/**
 * 501 reason for the run retry / kill routes: the bound journal lacks the
 * [AdminWriteOps] capability (issue #294), verbatim as the Ktor route.
 */
private const val ADMIN_WRITE_UNAVAILABLE =
    "journal does not implement the dev.suspendo.core.AdminWriteOps capability — " +
        "admin write operations are unavailable"

/** 501 reason for the requeue route, verbatim as the Ktor queue route. */
private const val QUEUE_REQUEUE_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.QueueJournal — queue requeue is unavailable"

/** 501 reason for the dead-letter route, verbatim as the Ktor queue route. */
private const val QUEUE_DEAD_LETTER_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.QueueJournal — queue dead-letter is unavailable"

/** 501 reason for the retention prune route, verbatim as the Ktor retention route. */
private const val RETENTION_PRUNE_UNAVAILABLE =
    "journal does not implement dev.suspendo.core.RetentionOps — retention prune is unavailable"

/**
 * Item states on which `QueueJournal.deadLetterItem` is a documented no-op
 * (D18): the dead-letter route refuses them up-front with `409` instead of
 * reporting a silent no-op as an accepted action, verbatim as the Ktor route.
 */
private val DEAD_LETTER_NO_OP_STATUSES: Set<QueueItemStatus> =
    setOf(QueueItemStatus.COMPLETED, QueueItemStatus.FAILED, QueueItemStatus.DEAD)

/**
 * The write half of the Boot admin endpoints (issue #294) — the Boot
 * counterpart of the Ktor run / queue / retention **write** routes, served as
 * one functional MVC [RouterFunction] the application's own dispatcher
 * renders, under the same `suspendo.admin.enabled` gate as the read routes
 * (the autoconfiguration composes [SuspendoAdminRoutes.router] with this
 * router into the single gated bean):
 *
 * - `POST {basePath}/runs/{workflowId}/retry` and `/kill` — [AdminWriteOps]
 *   mapped 1:1 (202 accepted / 404 no run / 409 live lease / 501);
 * - `POST {basePath}/queues/{queueName}/items/{itemId}/requeue` —
 *   `QueueJournal.requeueItem` mapped 1:1 (202 REQUEUED / 404 NOT_FOUND /
 *   409 NOT_TERMINAL / 400 a non-positive-integer id / 501);
 * - `POST {basePath}/queues/{queueName}/items/{itemId}/dead-letter` —
 *   `QueueJournal.deadLetterItem` behind the Ktor route's pre-read terminal
 *   guard: the row is read with `getQueueItem` first and an already-terminal
 *   item (COMPLETED / FAILED / DEAD) is refused with `409` **before** the
 *   write — the operation is a documented no-op there, and reporting the
 *   silent no-op as an accepted action would mislead the operator;
 * - `POST {basePath}/retention/prune?retention=&batchSize=` — exactly ONE
 *   bounded [RetentionOps.prune] per request, returning the honest per-table
 *   [PruneResult] counts; `retention` is an ISO-8601 duration (negative →
 *   400) and `batchSize` defaults to [DEFAULT_PRUNE_BATCH_SIZE] capped at
 *   [RETENTION_PRUNE_MAX_BATCH_SIZE] server-side (200 / 400 / 501).
 *
 * Capabilities are bound exactly as `SuspendoAdminRoutes` binds its read
 * capabilities — the same [Journal] bean cast per capability (`journal as?
 * AdminWriteOps` / `QueueJournal` / `RetentionOps`): each absent capability
 * keeps its routes answering 501 with a reason naming the missing interface
 * while the others serve — the testkit journals, which implement none of the
 * three, answer every write route 501. JSON rendering is the application's
 * own Jackson: the DTOs are the Ktor wire shapes of the same name
 * ([AdminActionDto], [QueueItemActionDto], [RetentionPruneDto]) and the error
 * bodies are `{"error": ...}` with the same message texts.
 */
internal class SuspendoAdminWriteRoutes(
    private val basePath: String,
    journal: Journal,
) {

    /** The journal's [AdminWriteOps] capability, `null` when absent (see the class KDoc). */
    private val writeOps: AdminWriteOps? = journal as? AdminWriteOps

    /** The journal's [QueueJournal] capability, `null` when absent (see the class KDoc). */
    private val queueJournal: QueueJournal? = journal as? QueueJournal

    /** The journal's [RetentionOps] capability, `null` when absent (see the class KDoc). */
    private val retentionOps: RetentionOps? = journal as? RetentionOps

    /**
     * The [RouterFunction] the autoconfiguration composes under [basePath].
     * Every route is a `POST` and every handler applies exactly one journal
     * write operation — the retention prune one bounded batch per request.
     */
    internal fun router(): RouterFunction<ServerResponse> = RouterFunctions.route()
        .POST("$basePath/runs/{workflowId}/retry") { request -> adminWrite(request, action = "retry") { retry(it) } }
        .POST("$basePath/runs/{workflowId}/kill") { request -> adminWrite(request, action = "kill") { kill(it) } }
        .POST("$basePath/queues/{queueName}/items/{itemId}/requeue") { request -> requeueItem(request) }
        .POST("$basePath/queues/{queueName}/items/{itemId}/dead-letter") { request -> deadLetterItem(request) }
        .POST("$basePath/retention/prune") { request -> retentionPrune(request) }
        .build()

    /**
     * Maps an [AdminWriteOps] operation 1:1 onto the response, verbatim as the
     * Ktor `handleAdminWrite`: `202` echoing `{workflowId, action, status:
     * "accepted"}`, `404` for a run the journal holds no rows for, `409` while
     * the run holds an unexpired worker lease.
     */
    private fun adminWrite(
        request: ServerRequest,
        action: String,
        op: suspend AdminWriteOps.(WorkflowId) -> AdminWriteResult,
    ): ServerResponse {
        val writeOps = this.writeOps ?: return respondCapabilityMissing(ADMIN_WRITE_UNAVAILABLE)
        val workflowId = request.pathVariable("workflowId")
        return when (runBlocking { writeOps.op(WorkflowId(workflowId)) }) {
            AdminWriteResult.ACCEPTED -> ServerResponse.status(HttpStatus.ACCEPTED)
                .body(AdminActionDto(workflowId = workflowId, action = action, status = "accepted"))
            AdminWriteResult.NOT_FOUND -> respondNotFound("no run with workflow id '$workflowId'")
            AdminWriteResult.LIVE_LEASE -> respondConflict("run '$workflowId' currently holds a live lease")
        }
    }

    /**
     * Maps `requeueItem` 1:1 onto the response: `202` on
     * [RequeueResult.REQUEUED], `404` on [RequeueResult.NOT_FOUND], `409` on
     * [RequeueResult.NOT_TERMINAL] (only `FAILED` and `DEAD` items are
     * requeueable — D18), verbatim as the Ktor route.
     */
    private fun requeueItem(request: ServerRequest): ServerResponse {
        val queueJournal = this.queueJournal ?: return respondCapabilityMissing(QUEUE_REQUEUE_UNAVAILABLE)
        val queueName = request.pathVariable("queueName")
        return parseQueueItemId(request.pathVariable("itemId")).fold(
            onFailure = { cause -> respondBadRequest(cause.message ?: "invalid queue item id") },
            onSuccess = { itemId ->
                when (runBlocking { queueJournal.requeueItem(QueueItemId(itemId)) }) {
                    RequeueResult.REQUEUED -> ServerResponse.status(HttpStatus.ACCEPTED)
                        .body(QueueItemActionDto(itemId = itemId, queueName = queueName, action = "requeue", status = "requeued"))
                    RequeueResult.NOT_FOUND -> respondNotFound("no queue item '$itemId'")
                    RequeueResult.NOT_TERMINAL -> respondConflict(
                        "queue item '$itemId' is not in a requeueable terminal state (FAILED or DEAD)",
                    )
                }
            },
        )
    }

    /**
     * Applies `deadLetterItem` with the Ktor route's pre-read terminal guard:
     * the current row is read with `getQueueItem` first — an unknown id is
     * `404`, an already-terminal item `409` **before** the journal write is
     * attempted — and only a live item reaches `deadLetterItem`. The journal
     * operation stays no-op-safe if the row transitions between the read and
     * the write.
     */
    private fun deadLetterItem(request: ServerRequest): ServerResponse {
        val queueJournal = this.queueJournal ?: return respondCapabilityMissing(QUEUE_DEAD_LETTER_UNAVAILABLE)
        val queueName = request.pathVariable("queueName")
        return parseQueueItemId(request.pathVariable("itemId")).fold(
            onFailure = { cause -> respondBadRequest(cause.message ?: "invalid queue item id") },
            onSuccess = { itemId ->
                val record = runBlocking { queueJournal.getQueueItem(QueueItemId(itemId)) }
                when {
                    record == null -> respondNotFound("no queue item '$itemId'")
                    record.status in DEAD_LETTER_NO_OP_STATUSES -> respondConflict(
                        "queue item '$itemId' is already ${record.status.name} — dead-letter is a no-op",
                    )
                    else -> {
                        runBlocking { queueJournal.deadLetterItem(QueueItemId(itemId)) }
                        ServerResponse.status(HttpStatus.ACCEPTED)
                            .body(QueueItemActionDto(itemId = itemId, queueName = queueName, action = "dead-letter", status = "dead"))
                    }
                }
            },
        )
    }

    /**
     * Executes exactly ONE bounded prune per request (D20): the operator
     * repeats calls until `prunedRuns` comes back below the batch size. The
     * `retention` cutoff is validated before the `batchSize` — the Ktor
     * route's order — and the resolved `batchSize` is capped at
     * [RETENTION_PRUNE_MAX_BATCH_SIZE] server-side by [parseBatchSize].
     */
    private fun retentionPrune(request: ServerRequest): ServerResponse {
        val retentionOps = this.retentionOps ?: return respondCapabilityMissing(RETENTION_PRUNE_UNAVAILABLE)
        return parseRetention(request.param("retention").orElse(null)).fold(
            onFailure = { cause -> respondBadRequest(cause.message ?: "invalid retention") },
            onSuccess = { retention ->
                parseBatchSize(request.param("batchSize").orElse(null)).fold(
                    onFailure = { cause -> respondBadRequest(cause.message ?: "invalid batchSize") },
                    onSuccess = { batchSize ->
                        ServerResponse.ok().body(runBlocking { retentionOps.prune(retention, batchSize) }.toDto())
                    },
                )
            },
        )
    }
}
