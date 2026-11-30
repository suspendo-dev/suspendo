package dev.suspendo.ktor

import dev.suspendo.core.RunListing
import dev.suspendo.core.RunSummary
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respond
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
 * The read-only admin routes (issue #28), registered by [Suspendo] under
 * `basePath` when the `admin { ... }` block is enabled:
 *
 * - `GET {basePath}/runs` — every listed run as a JSON array of
 *   [RunSummaryDto], in the journal's deterministic [RunListing] order;
 * - `GET {basePath}/runs/{workflowId}` — one run, or 404 when no listed run
 *   carries that id;
 * - 501 (Not Implemented) — [listing] is null, i.e. the bound journal does
 *   not implement the [RunListing] capability. Through the plugin this
 *   branch is **unreachable**: enabling admin fails fast at startup unless
 *   the journal implements [RunListing]. It exists so the route table stays
 *   complete and testable independently of the plugin lifecycle (the routes
 *   function takes the capability, not the whole plugin config).
 *
 * **Single-run lookup** reuses `runs()` and filters by id — the smaller
 * blast radius (issue #28). Extending [RunListing] with a `run(workflowId)`
 * member would touch core, the shared contract spec in suspendo-test, and
 * every backend; as a default method it would implement exactly this
 * scan-and-filter anyway, dressing an O(n) scan as an indexed lookup. Admin
 * routes are operator tooling, not a hot path, and `runs()` already orders
 * deterministically.
 *
 * No write operations (retry/kill) by design — see issue #28; write
 * endpoints arrive separately after the lease primitives settle.
 */
internal fun Route.suspendoAdminRoutes(basePath: String, listing: RunListing?) {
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
