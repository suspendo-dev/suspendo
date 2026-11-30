package dev.suspendo.ktor

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunSummary
import dev.suspendo.core.WorkflowId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable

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
 *   [RunSummaryDto], in the journal's deterministic [RunListing] order;
 * - `GET {basePath}/runs/{workflowId}` — one run, or 404 when no listed run
 *   carries that id;
 * - `POST {basePath}/runs/{workflowId}/retry` — clears an orphaned/failed
 *   run's lease so a worker adopts it (202 / 404 / 409 live lease / 501);
 * - `POST {basePath}/runs/{workflowId}/kill` — marks non-completed steps
 *   non-retryable FAILED and releases any expired lease so workers never adopt
 *   the run again (202 / 404 / 409 live lease / 501);
 * - 501 (Not Implemented) — the bound journal lacks the required capability
 *   ([RunListing] for reads, [AdminWriteOps] for writes).
 */
internal fun Route.suspendoAdminRoutes(
    basePath: String,
    listing: RunListing?,
    writeOps: AdminWriteOps? = null,
) {
    route(basePath) {
        get("/runs") {
            val runs = listing?.runs()
            if (runs == null) {
                call.respondCapabilityMissing()
            } else {
                call.respond(HttpStatusCode.OK, runs.map { it.toDto() })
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

        post("/runs/{workflowId}/retry") {
            call.handleAdminWrite(writeOps, action = "retry") { retry(it) }
        }

        post("/runs/{workflowId}/kill") {
            call.handleAdminWrite(writeOps, action = "kill") { kill(it) }
        }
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
 * 501 with a clear reason: the journal lacks the [RunListing] capability
 * (issue #28).
 */
private suspend fun ApplicationCall.respondCapabilityMissing() {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto("journal does not implement the dev.suspendo.core.RunListing capability — run listing is unavailable"),
    )
}
