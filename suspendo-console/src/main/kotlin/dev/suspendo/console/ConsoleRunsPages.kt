// TooManyFunctions: the D25 layout machinery keeps every page a handful of
// small HTML section renderers — the shape the sizing rule wants.
@file:Suppress("TooManyFunctions")

package dev.suspendo.console

import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSummary
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import io.ktor.http.HttpStatusCode
import io.ktor.server.html.respondHtml
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.TR
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.option
import kotlinx.html.p
import kotlinx.html.select
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr

private const val RUNS_PATH = "runs"

/** The run detail page's route pattern — the workflow id is the path segment. */
private const val RUN_DETAIL_PATH = "runs/{workflowId}"

private const val RUN_ID_PARAM = "workflowId"

/**
 * The listing pages' page-size ceiling (design notes D25): the configured
 * [ConsoleConfig.pageSize] applies below it, never above — the queue-items
 * route's limits verbatim (default 50, cap 500).
 */
internal const val MAX_PAGE_SIZE = 500

/**
 * The runs listing page (design notes D25 slice 2, issue #298): the whole
 * [RunListing.runs] listing materialized per request, narrowed in memory by
 * the workflow-id substring filter and the status filter (a plain GET form),
 * and paginated at the configured [ConsoleConfig.pageSize] capped at
 * [MAX_PAGE_SIZE] — the page states the honest ceiling (a cross-run filtered
 * backend listing is the #136-rule shape D25 explicitly deferred).
 */
internal val runsListingPage = ConsolePage(
    id = "runs",
    title = "Runs",
    path = RUNS_PATH,
    requiredCapability = RunListing::class,
    handle = { context ->
        val listing = context.journal as RunListing
        val q = request.queryParameters["q"]
        val status = request.queryParameters["status"]
        val filtered = listing.runs().filter {
            (q.isNullOrBlank() || it.workflowId.value.contains(q)) && matchesStatus(it, status)
        }
        val pageSize = minOf(context.pageSize, MAX_PAGE_SIZE)
        val pageCount = maxOf(1, (filtered.size + pageSize - 1) / pageSize)
        val page = (request.queryParameters["page"]?.toIntOrNull() ?: 1).coerceIn(1, pageCount)
        val visible = filtered.drop((page - 1) * pageSize).take(pageSize)
        respondHtml {
            consoleLayout(context) {
                renderRunsListing(context, RunsListingView(filtered.size, visible, q, status, page, pageCount))
            }
        }
    },
)

/**
 * The run detail page (design notes D25 slice 2, issue #298): the D24
 * [RunQuery.queryRun] snapshot rendered whole — the run header, the
 * payload-less step rows (with `schemaHash`), the `SCHEDULED` timers, and the
 * open waits — with the two honest states: a `null` snapshot (no header and no
 * child rows) renders the never-started not-found page, and a journal without
 * `RunQuery` answers the registry's 501-equivalent notice before this handler
 * runs. Read-only: no action forms (slice 3), and the read never touches the
 * header (D24's no-guarded-touch rule), stated on the page itself.
 */
internal val runDetailPage = ConsolePage(
    id = "run",
    title = "Run detail",
    path = RUN_DETAIL_PATH,
    requiredCapability = RunQuery::class,
    inNavigation = false,
    handle = { context ->
        val query = context.journal as RunQuery
        val id = WorkflowId(requireNotNull(parameters[RUN_ID_PARAM]) { "the route provides the workflow id segment" })
        val snapshot = query.queryRun(id)
        if (snapshot == null) {
            respondHtml(HttpStatusCode.NotFound) { consoleLayout(context) { renderNeverStarted(context, id) } }
        } else {
            respondHtml { consoleLayout(context) { renderSnapshot(context, snapshot) } }
        }
    },
)

/** What one render of the runs listing shows — the handler's computed slice. */
// LongParameterList: one view bundle is what the listing's renderer reads —
// the same single-bundle shape the layout machinery hands every page.
@Suppress("LongParameterList")
private class RunsListingView(
    val matchCount: Int,
    val visible: List<RunSummary>,
    val q: String?,
    val status: String?,
    val page: Int,
    val pageCount: Int,
)

/**
 * The status filter's honest semantics (design notes D25): `RunListing` is
 * header-blind — a run carries no header status, only its step rows' counts —
 * so a run matches when it carries **at least one journaled step row in that
 * status**. A blank filter matches everything; a name outside [StepStatus]
 * matches nothing (no run can carry it), never everything.
 */
private fun matchesStatus(run: RunSummary, raw: String?): Boolean {
    val requested = raw?.trim().orEmpty()
    if (requested.isEmpty()) return true
    val status = StepStatus.entries.firstOrNull { it.name == requested }
    return status != null && run.statusCounts.containsKey(status)
}

private fun FlowContent.renderRunsListing(context: ConsoleContext, view: RunsListingView) {
    h1 { +"Runs" }
    p(classes = "note") {
        +("The listing materializes whole per request — the id-substring and status filters and this pagination " +
            "apply in memory over RunListing.runs(); a cross-run filtered backend listing stays a deferred shape (design notes D25).")
    }
    renderFilters(context, view)
    p { +"Runs matching the current filters: ${view.matchCount}" }
    if (view.visible.isEmpty()) {
        p { +"No runs match." }
    } else {
        table {
            thead {
                tr {
                    th { +"Workflow id" }
                    th { +"Step statuses" }
                    th { +"Last activity" }
                    th { +"Leased by" }
                    th { +"Lease until" }
                }
            }
            tbody { view.visible.forEach { run -> tr { renderRunRow(context, run) } } }
        }
        renderPagination(context, view)
    }
}

private fun FlowContent.renderFilters(context: ConsoleContext, view: RunsListingView) {
    form(action = runsHref(context), method = FormMethod.get) {
        label {
            +"Workflow id contains "
            input(type = InputType.text, name = "q") { attributes["value"] = view.q.orEmpty() }
        }
        select {
            attributes["name"] = "status"
            option { attributes["value"] = ""; +"Any status" }
            StepStatus.entries.forEach { candidate ->
                option {
                    attributes["value"] = candidate.name
                    if (candidate.name == view.status?.trim()) attributes["selected"] = "selected"
                    +candidate.name
                }
            }
        }
        button(type = ButtonType.submit) { +"Filter" }
    }
}

private fun TR.renderRunRow(context: ConsoleContext, run: RunSummary) {
    td { a(href = runDetailHref(context, run.workflowId)) { +run.workflowId.value } }
    td { +(run.statusCounts.entries.joinToString { "${it.key.name} ${it.value}" }.ifEmpty { "no step rows" }) }
    td { +(run.lastActivityAt?.toString() ?: "—") }
    td { +(run.leasedBy ?: "—") }
    td { +(run.leaseUntil?.toString() ?: "—") }
}

private fun FlowContent.renderPagination(context: ConsoleContext, view: RunsListingView) {
    p {
        +"Page ${view.page} of ${view.pageCount}."
        if (view.page > 1) {
            +" "
            a(href = pageHref(context, view, view.page - 1)) { +"Previous" }
        }
        if (view.page < view.pageCount) {
            +" "
            a(href = pageHref(context, view, view.page + 1)) { +"Next" }
        }
    }
}

private fun FlowContent.renderNeverStarted(context: ConsoleContext, id: WorkflowId) {
    h1 { +"Run ${id.value}" }
    p {
        +("Never started — the journal holds no header row and no child rows for this id " +
            "(the admin route's 404, in the console's HTML shape).")
    }
    p { a(href = runsHref(context)) { +"Back to the runs list" } }
}

private fun FlowContent.renderSnapshot(context: ConsoleContext, snapshot: RunSnapshot) {
    h1 { +"Run ${snapshot.workflowId.value}" }
    p(classes = "note") {
        +("Read-only — this page never touches the run's header (design note D24's no-guarded-touch rule): viewing a " +
            "run never moves its retention clock. Run actions land in the console's next slice.")
    }
    renderHeaderSection(snapshot)
    renderStepsSection(snapshot)
    renderTimersSection(snapshot)
    renderWaitsSection(snapshot)
    p { a(href = runsHref(context)) { +"Back to the runs list" } }
}

private fun FlowContent.renderHeaderSection(snapshot: RunSnapshot) {
    h2 { +"Run header" }
    val header = snapshot.header
    table {
        tbody {
            tr { th { +"Status" }; td { +(header?.status?.name ?: "no header row (a headerless run)") } }
            tr { th { +"Updated at" }; td { +(header?.updatedAt?.toString() ?: "—") } }
            tr { th { +"Fence" }; td { +(header?.fence?.toString() ?: "—") } }
        }
    }
}

private fun FlowContent.renderStepsSection(snapshot: RunSnapshot) {
    h2 { +"Steps" }
    if (snapshot.steps.isEmpty()) {
        p { +"No journaled steps." }
        return
    }
    table {
        thead {
            tr {
                th { +"Name" }
                th { +"Status" }
                th { +"Attempt" }
                th { +"Retryable" }
                th { +"Error" }
                th { +"Schema hash" }
                th { +"Updated at" }
            }
        }
        tbody {
            snapshot.steps.forEach { row ->
                tr {
                    td { +row.name }
                    td { +row.status.name }
                    td { +row.attempt.toString() }
                    td { +(row.retryable?.toString() ?: "—") }
                    td { +(row.errorMessage ?: "—") }
                    td { +(row.schemaHash ?: "pre-guardrail") }
                    td { +(row.updatedAt?.toString() ?: "—") }
                }
            }
        }
    }
}

private fun FlowContent.renderTimersSection(snapshot: RunSnapshot) {
    h2 { +"Pending timers" }
    if (snapshot.pendingTimers.isEmpty()) {
        p { +"None — no SCHEDULED timers." }
        return
    }
    table {
        thead { tr { th { +"Name" }; th { +"Due at" }; th { +"Status" } } }
        tbody {
            snapshot.pendingTimers.forEach { timer ->
                tr {
                    td { +timer.ref.name }
                    td { +timer.dueAt.toString() }
                    td { +timer.status.name }
                }
            }
        }
    }
}

private fun FlowContent.renderWaitsSection(snapshot: RunSnapshot) {
    h2 { +"Open waits" }
    if (snapshot.openWaits.isEmpty()) {
        p { +"None — no WAITING signal or update waits." }
        return
    }
    table {
        thead { tr { th { +"Wait" }; th { +"Signal" }; th { +"Deadline" } } }
        tbody {
            snapshot.openWaits.forEach { wait ->
                tr {
                    td { +wait.ref.waitName }
                    td { +wait.signalName }
                    td { +(wait.deadline?.toString() ?: "no deadline") }
                }
            }
        }
    }
}

private fun runsHref(context: ConsoleContext): String = "${context.basePath}/$RUNS_PATH"

/** The href a runs-listing row follows to its run detail page. */
internal fun runDetailHref(context: ConsoleContext, id: WorkflowId): String =
    "${context.basePath}/$RUNS_PATH/${urlEncode(id.value)}"

private fun pageHref(context: ConsoleContext, view: RunsListingView, page: Int): String =
    "${runsHref(context)}?${listingQuery(view.q, view.status, page)}"

/** The listing's query string: the non-blank filters plus the page, preserving both across pages. */
private fun listingQuery(q: String?, status: String?, page: Int): String =
    buildMap {
        q?.takeIf { it.isNotBlank() }?.let { put("q", it) }
        status?.takeIf { it.isNotBlank() }?.let { put("status", it) }
        put("page", page.toString())
    }.entries.joinToString("&") { "${it.key}=${urlEncode(it.value)}" }

private fun urlEncode(value: String): String =
    URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")
