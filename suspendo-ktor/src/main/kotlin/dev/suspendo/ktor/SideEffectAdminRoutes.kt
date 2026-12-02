package dev.suspendo.ktor

import dev.suspendo.core.Clock
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.time.Duration
import java.time.Instant

/** JSON wire format of an unknown-outcome (`INTENT_RECORDED`) side effect (D12). */
@Serializable
internal data class UnknownSideEffectDto(
    val workflowId: String,
    val name: String,
    val idempotencyKey: String,
    val createdAt: String?,
    val age: String?,
)

/** Optional JSON request body for `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-complete`. */
@Serializable
internal data class ResolveCompletedRequestDto(val payload: String? = null)

/** Optional JSON request body for `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-fail`. */
@Serializable
internal data class ResolveFailedRequestDto(val message: String? = null)

/** JSON response body for an accepted side-effect resolution operation. */
@Serializable
internal data class SideEffectResolutionDto(
    val workflowId: String,
    val name: String,
    val action: String,
    val status: String,
)

internal fun SideEffectRecord.toUnknownDto(now: Instant): UnknownSideEffectDto {
    val elapsed = createdAt?.let {
        val raw = Duration.between(it, now)
        if (raw.isNegative) Duration.ZERO else raw
    }
    return UnknownSideEffectDto(
        workflowId = ref.workflowId.value,
        name = ref.name,
        idempotencyKey = idempotencyKey,
        createdAt = createdAt?.toString(),
        age = elapsed?.toString(),
    )
}

/**
 * Side-effect resolution admin routes mounted under [basePath] when `admin { ... }` is enabled:
 *
 * - `GET {basePath}/side-effects/unknown` — lists `INTENT_RECORDED` rows (`200` / `501`);
 * - `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-complete` (`202` / `400` / `404` / `409` / `501`);
 * - `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-fail` (`202` / `400` / `404` / `409` / `501`);
 * - `POST {basePath}/side-effects/{workflowId}/{stepName}/allow-retry` (`202` / `404` / `409` / `501`).
 */
internal fun Route.suspendoSideEffectAdminRoutes(
    basePath: String,
    resolutionOps: SideEffectResolutionOps?,
    clock: Clock = Clock.system,
) {
    route(basePath) {
        get("/side-effects/unknown") {
            if (resolutionOps == null) {
                call.respondResolutionUnavailable("side-effect listing")
            } else {
                val now = clock.now()
                call.respond(HttpStatusCode.OK, resolutionOps.listUnknownSideEffects().map { it.toUnknownDto(now) })
            }
        }

        post("/side-effects/{workflowId}/{stepName}/resolve-complete") {
            call.handleSideEffectResolution(resolutionOps, SideEffectAdminAction.RESOLVE_COMPLETE) { ref ->
                val body = call.decodeOptionalJson(ResolveCompletedRequestDto()) ?: return@handleSideEffectResolution null
                resolveCompleted(ref, body.payload)
            }
        }

        post("/side-effects/{workflowId}/{stepName}/resolve-fail") {
            call.handleSideEffectResolution(resolutionOps, SideEffectAdminAction.RESOLVE_FAIL) { ref ->
                val body = call.decodeOptionalJson(ResolveFailedRequestDto()) ?: return@handleSideEffectResolution null
                resolveFailed(ref, body.message)
            }
        }

        post("/side-effects/{workflowId}/{stepName}/allow-retry") {
            call.handleSideEffectResolution(resolutionOps, SideEffectAdminAction.ALLOW_RETRY) { ref ->
                allowRetry(ref)
            }
        }
    }
}

private enum class SideEffectAdminAction(val actionName: String, val resolvedStatus: String) {
    RESOLVE_COMPLETE("resolve-complete", "completed"),
    RESOLVE_FAIL("resolve-fail", "failed"),
    ALLOW_RETRY("allow-retry", "retry-allowed"),
}

private suspend fun ApplicationCall.handleSideEffectResolution(
    resolutionOps: SideEffectResolutionOps?,
    action: SideEffectAdminAction,
    op: suspend SideEffectResolutionOps.(StepRef) -> SideEffectResolutionResult?,
) {
    if (resolutionOps == null) {
        respondResolutionUnavailable("side-effect ${action.actionName}")
        return
    }
    val workflowId = parameters["workflowId"].orEmpty()
    val stepName = parameters["stepName"].orEmpty()
    val result = resolutionOps.op(StepRef(WorkflowId(workflowId), stepName)) ?: return
    when (result) {
        SideEffectResolutionResult.RESOLVED -> respond(
            HttpStatusCode.Accepted,
            SideEffectResolutionDto(
                workflowId = workflowId,
                name = stepName,
                action = action.actionName,
                status = action.resolvedStatus,
            ),
        )
        SideEffectResolutionResult.NOT_FOUND -> respond(
            HttpStatusCode.NotFound,
            AdminErrorDto("no side effect '$stepName' in workflow '$workflowId'"),
        )
        SideEffectResolutionResult.ALREADY_RESOLVED -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("side effect '$stepName' in workflow '$workflowId' is already resolved"),
        )
        SideEffectResolutionResult.LIVE_LEASE -> respond(
            HttpStatusCode.Conflict,
            AdminErrorDto("workflow '$workflowId' currently holds a live lease"),
        )
    }
}

private suspend fun ApplicationCall.respondResolutionUnavailable(feature: String) {
    respond(
        HttpStatusCode.NotImplemented,
        AdminErrorDto(
            "journal does not implement dev.suspendo.core.SideEffectResolutionOps — $feature is unavailable",
        ),
    )
}

private suspend inline fun <reified T> ApplicationCall.decodeOptionalJson(default: T): T? {
    val raw = receiveText()
    if (raw.isBlank()) return default
    return try {
        Json.decodeFromString<T>(raw)
    } catch (e: SerializationException) {
        respond(HttpStatusCode.BadRequest, AdminErrorDto("invalid JSON request body: ${e.message}"))
        null
    }
}
