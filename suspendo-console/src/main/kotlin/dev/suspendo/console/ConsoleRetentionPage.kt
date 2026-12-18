// TooManyFunctions: one D25 page keeps its parse, handlers, and HTML sections
// in one file — the Runs pages' shape (the sizing rule's wanted shape).
@file:Suppress("TooManyFunctions")

package dev.suspendo.console

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.PruneResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.ktor.SuspendoRetentionPrunerJobKey
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.server.request.receiveParameters
import java.time.Duration
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.p

/**
 * Hard cap for the prune form's `batchSize` input — the retention admin
 * route's cap (issue #120): one console click deletes at most 1000 runs, the
 * same bound a direct `POST {basePath}/retention/prune` carries.
 */
internal const val RETENTION_MAX_BATCH_SIZE: Int = 1000

/** What one render of the retention page shows: the observed pruner state plus the dry-run result. */
internal data class RetentionView(
    /**
     * Whether the Ktor-hosted scheduled prune loop registered in this
     * application ([SuspendoRetentionPrunerJobKey], bound at
     * `ApplicationStarted`). `false` — nothing is visible from the console
     * module's dependencies: the Ktor `retention { ... }` block is not
     * enabled here, and a host-hosted pruner (the Spring
     * `SuspendoRetentionPruner`) runs where the console cannot observe it.
     */
    val loopRegistered: Boolean,

    /** Whether the registered loop is still active (cancelled at `ApplicationStopping`). */
    val loopRunning: Boolean,

    /** The dry-run result for [countRetention], or `null` — the request carried no `retention`. */
    val prunableCount: Int?,

    /** The retention string the dry run was answered for (echoed on the page). */
    val countRetention: String?,
)

/** The retention page's href — the dry-run form, the prune form, and the redirect target. */
internal fun retentionHref(context: ConsoleContext): String =
    context.basePath.trimEnd('/') + "/retention"

/**
 * The console's retention page (design notes D25 slice 7, issue #303): the
 * count dry-run over `RetentionOps.countPrunable` (a `retention` input,
 * deleting nothing), the one-batch prune over `RetentionOps.prune` (a
 * `batchSize` input, default 100, capped at 1000 — the admin route's
 * validation) with the honest per-table `PruneResult` counts rendered as the
 * flash, and the scheduled-prune state rendered from exactly what the console
 * module can observe. **No prune-all** (D25): the page states that every prune
 * is bounded by its batch size. Registered under the `RetentionOps` capability
 * gate; the form-post route sits behind the same gate.
 */
internal val consoleRetentionPage: ConsolePage = ConsolePage(
    id = "retention",
    title = "Retention",
    path = "retention",
    requiredCapability = RetentionOps::class,
    // The registry's capability gate guarantees the cast: these handlers only
    // run for a RetentionOps-capable journal.
    handle = { context ->
        val retentionOps = checkNotNull(context.journal as? RetentionOps)
        respondRetention(context, retentionOps)
    },
    handlePost = { context ->
        val retentionOps = checkNotNull(context.journal as? RetentionOps)
        handlePruneForm(context, retentionOps)
    },
)

/** The page's GET: the scheduled-prune state, the optional dry-run count, and the two forms. */
private suspend fun ApplicationCall.respondRetention(context: ConsoleContext, retentionOps: RetentionOps) {
    val loopJob = application.attributes.getOrNull(SuspendoRetentionPrunerJobKey)
    val rawRetention = request.queryParameters["retention"]
    if (rawRetention.isNullOrBlank()) {
        respondHtml {
            consoleLayout(context) {
                retentionBody(context, RetentionView(loopJob != null, loopJob?.isActive == true, null, null))
            }
        }
        return
    }
    val retention = parseRetention(rawRetention).getOrElse { cause ->
        respondRetentionProblem(context, HttpStatusCode.BadRequest, cause.message ?: "invalid retention")
        return
    }
    val count = retentionOps.countPrunable(retention)
    respondHtml {
        consoleLayout(context) {
            retentionBody(context, RetentionView(loopJob != null, loopJob?.isActive == true, count, rawRetention))
        }
    }
}

/**
 * Applies the prune form: parses the required `retention` and the optional
 * `batchSize` with the admin route's validation, executes exactly ONE bounded
 * `RetentionOps.prune`, and answers 303 back to the page with the honest
 * per-table counts as the flash (post/redirect/get). A malformed input renders
 * the admin route's `400` wording inline — the same posture as the queues
 * page's form refusals.
 */
private suspend fun ApplicationCall.handlePruneForm(context: ConsoleContext, retentionOps: RetentionOps) {
    val form = receiveParameters()
    val retention = parseRetention(form["retention"]).getOrElse { cause ->
        respondRetentionProblem(context, HttpStatusCode.BadRequest, cause.message ?: "invalid retention")
        return
    }
    val batchSize = parseBatchSize(form["batchSize"]).getOrElse { cause ->
        respondRetentionProblem(context, HttpStatusCode.BadRequest, cause.message ?: "invalid batchSize")
        return
    }
    val result = retentionOps.prune(retention, batchSize)
    respondSeeOther(retentionHref(context), flash = prunedFlash(result))
}

/** The admin route's `retention` parameter validation, verbatim (issue #120, D20). */
private fun parseRetention(raw: String?): Result<Duration> = when {
    raw.isNullOrBlank() ->
        Result.failure(
            IllegalArgumentException(
                "missing required retention — an ISO-8601 duration, e.g. retention=PT168H",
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
 * The admin route's optional `batchSize` validation, verbatim (issue #120):
 * absent or blank means [DEFAULT_PRUNE_BATCH_SIZE], a positive integer is
 * capped at [RETENTION_MAX_BATCH_SIZE], anything else is refused.
 */
private fun parseBatchSize(raw: String?): Result<Int> {
    if (raw.isNullOrBlank()) return Result.success(DEFAULT_PRUNE_BATCH_SIZE)
    val parsed = raw.toIntOrNull()
    return when {
        parsed == null || parsed <= 0 ->
            Result.failure(IllegalArgumentException("invalid batchSize '$raw' — expected a positive integer"))
        else -> Result.success(minOf(parsed, RETENTION_MAX_BATCH_SIZE))
    }
}

/** The prune outcome's flash line: one count per journal table, the `PruneResult` rendered honestly. */
internal fun prunedFlash(result: PruneResult): String = buildString {
    append("Pruned ${result.prunedRuns} runs — steps ${result.stepsDeleted}")
    append(", timers ${result.timersDeleted}")
    append(", signals ${result.signalsDeleted}")
    append(", signal waits ${result.signalWaitsDeleted}")
    append(", side effects ${result.sideEffectsDeleted}")
    append(", queue items ${result.queueItemsDeleted}")
    append(", events ${result.eventsDeleted}")
    append(" (one bounded batch — there is no prune-all)")
}

/** A refusal state rendered inside the layout: the malformed retention/batchSize form post (400). */
private suspend fun ApplicationCall.respondRetentionProblem(
    context: ConsoleContext,
    status: HttpStatusCode,
    message: String,
) {
    respondHtml(status) { consoleLayout(context) { retentionProblemBody(message) } }
}

/**
 * The retention page body (design notes D25 slice 7, issue #303): the
 * scheduled-prune state rendered from what the console can observe, the
 * `countPrunable` dry-run (a plain GET form; the count deletes nothing), and
 * the one-batch prune form — with the no-prune-all posture stated on the page.
 */
internal fun FlowContent.retentionBody(context: ConsoleContext, view: RetentionView) {
    h1 { +"Retention" }
    p(classes = "note") {
        +("Terminal-run history cleanup: a run is prunable once its header has been terminal (COMPLETED or FAILED) " +
            "longer than the retention cutoff, judged by the backend clock. There is no prune-all (design notes D25) — " +
            "every prune deletes at most one bounded batch.")
    }
    scheduledPruneState(view)
    h2 { +"Dry run — how many runs are prunable?" }
    if (view.prunableCount != null) {
        p { +"Prunable runs at retention ${view.countRetention}: ${view.prunableCount}" }
    }
    form(action = retentionHref(context), method = FormMethod.get) {
        label {
            +"Retention (ISO-8601, e.g. PT168H) "
            input(type = InputType.text, name = "retention") { attributes["value"] = view.countRetention.orEmpty() }
        }
        button(type = ButtonType.submit) { +"Count" }
    }
    h2 { +"Prune one batch" }
    form(action = retentionHref(context), method = FormMethod.post) {
        label {
            +"Retention (ISO-8601) "
            input(type = InputType.text, name = "retention")
        }
        label {
            +"Batch size (default 100, capped at 1000) "
            input(type = InputType.number, name = "batchSize")
        }
        button(type = ButtonType.submit) { +"Prune one batch" }
    }
}

/**
 * The scheduled-prune state, rendered honestly from what the console module
 * can observe (issue #303): the Ktor-hosted loop registers its job on the
 * application at `ApplicationStarted`; anything else — configuration values,
 * a Spring-hosted pruner — is outside the console module's dependencies and
 * renders as the stated limitation, never as a guessed state.
 */
private fun FlowContent.scheduledPruneState(view: RetentionView) {
    h2 { +"Scheduled prune" }
    when {
        view.loopRunning ->
            p {
                +("A scheduled prune loop is active in this application (the Ktor retention { ... } block's " +
                    "drain-aware loop). Its configured retention and batch size are not visible to the console module.")
            }
        view.loopRegistered ->
            p { +"The scheduled prune loop registered in this application is not running (the application is stopping)." }
        else ->
            p {
                +("No scheduled prune loop is visible from the console module: the Ktor retention { ... } block is " +
                    "not enabled in this application, and a host-hosted pruner (the Spring SuspendoRetentionPruner) " +
                    "runs where the console module cannot observe it. Manual prunes through the form below work " +
                    "either way.")
            }
    }
}

/** The malformed-form notice body — the retention page's rendered error state (400). */
internal fun FlowContent.retentionProblemBody(message: String) {
    h1 { +"Retention" }
    p { +message }
}
