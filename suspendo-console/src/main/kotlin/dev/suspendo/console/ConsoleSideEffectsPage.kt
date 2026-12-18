package dev.suspendo.console

import dev.suspendo.core.Clock
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters

/**
 * The console's side-effect resolution page (design notes D25 slice 6, issue
 * #302): the unknown-outcome list over `listUnknownSideEffects()` (oldest
 * first, the admin listing's order) with the age rendered and keys past the
 * host-declared `maxKeyAge` guardrail ([ConsoleConfig.sideEffectMaxKeyAge])
 * called out, and the three guarded resolution forms over
 * `resolveCompleted` / `resolveFailed` / `allowRetry` whose every typed
 * outcome — `RESOLVED`, `NOT_FOUND`, `ALREADY_RESOLVED`, and `LIVE_LEASE` —
 * renders as the flash. The D12 evidence queue's face. Registered under the
 * `SideEffectResolutionOps` capability gate: hidden from the navigation
 * without the capability, the 501-equivalent notice when addressed directly.
 */
internal val consoleSideEffectsPage: ConsolePage = ConsolePage(
    id = "side-effects",
    title = "Side effects",
    path = "side-effects",
    requiredCapability = SideEffectResolutionOps::class,
    // The registry's capability gate guarantees the casts: these handlers only
    // run for a SideEffectResolutionOps-capable journal.
    handle = { context ->
        val ops = checkNotNull(context.journal as? SideEffectResolutionOps)
        val rows = ops.listUnknownSideEffects()
            .map { it.toUnknownRow(Clock.system.now(), context.sideEffectMaxKeyAge) }
        respondHtml { consoleLayout(context) { unknownSideEffectsBody(context, rows) } }
    },
    handlePost = { context ->
        val ops = checkNotNull(context.journal as? SideEffectResolutionOps)
        handleSideEffectResolution(context, ops)
    },
)

/**
 * Applies one resolution form; answers 303 back to the list with the typed
 * outcome — the refusals included — as the flash (post/redirect/get), the
 * queues page's answer. A blank payload or message means `null` — the admin
 * routes' optional-JSON-body posture. An unsupported action verb redirects
 * back with the refusal, like the queues page's wording.
 */
private suspend fun ApplicationCall.handleSideEffectResolution(
    context: ConsoleContext,
    ops: SideEffectResolutionOps,
) {
    val form = receiveParameters()
    val workflowId = form["workflowId"].orEmpty()
    val stepName = form["stepName"].orEmpty()
    val ref = StepRef(WorkflowId(workflowId), stepName)
    val flash = when (form["action"]) {
        "resolve-complete" ->
            resolutionFlash(
                action = "resolve-complete",
                ref = ref,
                result = ops.resolveCompleted(ref, form["payload"]?.takeIf { it.isNotBlank() }),
            )
        "resolve-fail" ->
            resolutionFlash(
                action = "resolve-fail",
                ref = ref,
                result = ops.resolveFailed(ref, form["message"]?.takeIf { it.isNotBlank() }),
            )
        "allow-retry" -> resolutionFlash("allow-retry", ref, ops.allowRetry(ref))
        else -> "unsupported side-effect resolution action '${form["action"].orEmpty()}'"
    }
    respondSeeOther(sideEffectsHref(context), flash = flash)
}

/**
 * Maps `SideEffectResolutionResult` 1:1 onto the operator's flash message —
 * the admin routes' mapping (`202` / `404` / `409` already-resolved / `409`
 * live lease), in the console's one-shot-message shape. The applied wording
 * names the action so the operator reads what landed, not just that the post
 * was accepted.
 */
private fun resolutionFlash(action: String, ref: StepRef, result: SideEffectResolutionResult): String {
    val subject = "side effect '${ref.name}' in workflow '${ref.workflowId.value}'"
    return when (result) {
        SideEffectResolutionResult.RESOLVED -> when (action) {
            "resolve-complete" -> "$subject resolved as completed"
            "resolve-fail" -> "$subject resolved as failed"
            else -> "$subject cleared for retry — the next replay registers a fresh intent"
        }
        SideEffectResolutionResult.NOT_FOUND -> "no $subject"
        SideEffectResolutionResult.ALREADY_RESOLVED -> "$subject is already resolved"
        SideEffectResolutionResult.LIVE_LEASE ->
            "workflow '${ref.workflowId.value}' currently holds a live lease — " +
                "resolution of $subject is refused while a worker may be running"
    }
}
