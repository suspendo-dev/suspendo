// TooManyFunctions: one D25 page keeps its capability reads and HTML sections
// in one file — the Runs pages' shape.
@file:Suppress("TooManyFunctions")

package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import kotlinx.html.FlowContent
import kotlinx.html.a
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.p
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr

/**
 * The meter names the console links instead of faking (design notes D25,
 * issue #303): each is recorded when something happens — a completed prune
 * batch, a replay-time schema mismatch, a first-run step completion — and
 * lives in the host's metrics system, which the console module does not
 * depend on; the journal holds no row to replay them from. The
 * `suspendo.sideeffects.unknown` gauge is deliberately absent: it scrapes a
 * journal count (`SideEffectResolutionOps.countUnknownSideEffects`), which
 * the panel reads and renders like its other numbers (issue #325). Names
 * match `SuspendoMetrics`' constants verbatim; the console module has no
 * Micrometer dependency, so they are carried as the literal strings the
 * binders register.
 */
internal val LINKED_EVENT_TIME_METERS: List<String> = listOf(
    "suspendo.retention.pruned",
    "suspendo.step.schema.mismatch",
    "suspendo.step.duration",
)

/**
 * What one render of the metrics summary shows: every panel item is the
 * journal's capability-read number (`null` — the capability is missing, the
 * item renders the 501-equivalent notice) plus the link target for the
 * event-time meters.
 */
internal data class MetricsView(
    /** Stored step rows per status, or `null` without `StepStatusCounts`. */
    val stepCounts: Map<StepStatus, Int>?,

    /** Unknown-outcome side-effect intents awaiting resolution, or `null` without `SideEffectResolutionOps`. */
    val unknownSideEffects: Int?,

    /** Per-registered-queue pending/dead counts, or `null` without `QueueJournal`. */
    val queueRows: List<MetricsQueueRow>?,

    /** Stored schedule rows per status, or `null` without `ScheduleJournal`. */
    val scheduleCounts: Map<ScheduleStatus, Int>?,

    /** The runs' open waits total, or `null` without `RunQuery`. */
    val openWaits: Int?,

    /** The host's metrics endpoint path ([ConsoleConfig.metricsPath]) or `null`. */
    val metricsPath: String?,

    /** The href of the Side effects page — where the unknown intents are listed and resolved. */
    val sideEffectsPageHref: String,
)

/** One registered queue's metrics row — the queue gauges' numbers, read per render. */
internal data class MetricsQueueRow(val name: String, val depth: Long, val dead: Long)

/** The one-meter link href: the Micrometer metrics-endpoint convention, `<metricsPath>/<meter-name>`. */
internal fun meterHref(metricsPath: String, meter: String): String =
    metricsPath.trimEnd('/') + "/" + meter

/**
 * The console's metrics summary page (design notes D25 slice 7, issue #303):
 * the counts the bound journal can answer through its capabilities — steps by
 * status (`StepStatusCounts`), unknown side effects
 * (`SideEffectResolutionOps.countUnknownSideEffects`), queue depth/dead
 * (`QueueJournal` over the registered spec domain), schedule rows
 * (`ScheduleJournal`), open waits (`RunQuery` per listed run) — each item
 * gated on its capability (missing → the 501-equivalent notice, rendered in
 * place), and the event-time meters rendered as **links** to the host's
 * metrics endpoint, never faked. The page always renders (no page-level
 * capability): the summary's value survives partial capability, unlike a
 * data page's whole surface.
 */
internal val consoleMetricsPage: ConsolePage = ConsolePage(
    id = "metrics",
    title = "Metrics",
    path = "metrics",
    requiredCapability = null,
    handle = { context -> respondMetrics(context) },
)

/** Reads every capability the summary serves and renders the panel. */
private suspend fun ApplicationCall.respondMetrics(context: ConsoleContext) {
    val stepCounts = (context.journal as? StepStatusCounts)?.statusCounts()
    val unknownSideEffects = (context.journal as? SideEffectResolutionOps)?.countUnknownSideEffects()
    val queueRows = (context.journal as? QueueJournal)?.let { journal -> queueRows(context, journal) }
    val scheduleCounts = (context.journal as? ScheduleJournal)?.let { journal -> scheduleCounts(journal) }
    val openWaits = (context.journal as? RunQuery)?.let { query -> openWaits(context.journal, query) }
    respondHtml {
        consoleLayout(context) {
            metricsBody(
                MetricsView(
                    stepCounts,
                    unknownSideEffects,
                    queueRows,
                    scheduleCounts,
                    openWaits,
                    context.metricsPath,
                    context.href(consoleSideEffectsPage),
                ),
            )
        }
    }
}

/** The per-queue depth/dead rows over the registered spec domain — the queue gauges' tag domain. */
private suspend fun queueRows(context: ConsoleContext, journal: QueueJournal): List<MetricsQueueRow> =
    context.queueSpecs.map { spec ->
        MetricsQueueRow(
            name = spec.name,
            depth = journal.countQueueItems(spec.name, QueueItemStatus.PENDING),
            dead = journal.countQueueItems(spec.name, QueueItemStatus.DEAD),
        )
    }

/** The stored schedule rows grouped by status (`ScheduleRecord.status`). */
private suspend fun scheduleCounts(journal: ScheduleJournal): Map<ScheduleStatus, Int> =
    journal.listSchedules().groupingBy { it.status }.eachCount()

/**
 * The open waits total: `RunQuery` is per-run, so the count queries each
 * listed run's snapshot — the same whole-listing materialization the Runs page
 * renders, with its cost stated on the page.
 */
private suspend fun openWaits(journal: Journal, query: RunQuery): Int =
    (journal as RunListing).runs().sumOf { run -> query.queryRun(run.workflowId)?.openWaits?.size ?: 0 }

/**
 * The metrics summary body (design notes D25 slice 7, issue #303): one
 * capability-gated panel item per journal capability, and the event-time
 * meters linked to the host's metrics endpoint. A missing capability renders
 * the item's 501-equivalent notice in place — the summary page itself always
 * serves, so one missing capability never blanks the whole panel.
 */
internal fun FlowContent.metricsBody(view: MetricsView) {
    h1 { +"Metrics" }
    p(classes = "note") {
        +("Capability-read numbers, queried per render — the console never caches a count. The event-time meters " +
            "at the bottom are links into the host's metrics system, never numbers this page computes.")
    }
    stepsSection(view)
    unknownSideEffectsSection(view)
    queuesSection(view)
    schedulesSection(view)
    waitsSection(view)
    linkedMetersSection(view)
}

/**
 * The unknown-side-effects panel item: gated on `SideEffectResolutionOps`.
 * The number is the one the `suspendo.sideeffects.unknown` gauge scrapes,
 * read here from the journal itself, with a pointer to the page that lists
 * and resolves the intents.
 */
private fun FlowContent.unknownSideEffectsSection(view: MetricsView) {
    h2 { +"Unknown side effects" }
    val unknown = view.unknownSideEffects ?: return capabilityMissingNotice("dev.suspendo.core.SideEffectResolutionOps")
    p {
        +"Unknown side effects: $unknown intents awaiting operator resolution — the count the "
        a(href = view.sideEffectsPageHref) { +"Side effects page" }
        +" lists and resolves (the number the suspendo.sideeffects.unknown gauge scrapes)."
    }
}

/** The steps-by-status panel item: gated on `StepStatusCounts`, every status rendered (absent rows read 0). */
private fun FlowContent.stepsSection(view: MetricsView) {
    h2 { +"Steps by status" }
    val counts = view.stepCounts ?: return capabilityMissingNotice("dev.suspendo.core.StepStatusCounts")
    table {
        thead { tr { th { +"Status" }; th { +"Rows" } } }
        tbody {
            StepStatus.entries.forEach { status ->
                tr { td { +status.name }; td { +(counts[status] ?: 0).toString() } }
            }
        }
    }
}

/** The queues panel item: gated on `QueueJournal`, over the registered spec domain (the gauges' tag domain). */
private fun FlowContent.queuesSection(view: MetricsView) {
    h2 { +"Queues" }
    val rows = view.queueRows ?: return capabilityMissingNotice("dev.suspendo.core.QueueJournal")
    if (rows.isEmpty()) {
        p { +"No queues are registered on this host — the queue gauges' tag domain is the declared specs." }
        return
    }
    table {
        thead { tr { th { +"Queue" }; th { +"Pending depth" }; th { +"Dead" } } }
        tbody {
            rows.forEach { row ->
                tr { td { +row.name }; td { +row.depth.toString() }; td { +row.dead.toString() } }
            }
        }
    }
}

/** The schedules panel item: gated on `ScheduleJournal`, the stored rows grouped by status. */
private fun FlowContent.schedulesSection(view: MetricsView) {
    h2 { +"Schedules" }
    val counts = view.scheduleCounts ?: return capabilityMissingNotice("dev.suspendo.core.ScheduleJournal")
    table {
        thead { tr { th { +"Status" }; th { +"Schedules" } } }
        tbody {
            ScheduleStatus.entries.forEach { status ->
                tr { td { +status.name }; td { +(counts[status] ?: 0).toString() } }
            }
        }
    }
}

/** The open-waits panel item: gated on `RunQuery`, stating the per-run query cost honestly. */
private fun FlowContent.waitsSection(view: MetricsView) {
    h2 { +"Open waits" }
    val openWaits = view.openWaits ?: return capabilityMissingNotice("dev.suspendo.core.RunQuery")
    p {
        +"Open waits: $openWaits waiting rows across every listed run "
        +("— RunQuery is per-run, so the count queries each listed run's snapshot (the Runs page's " +
            "whole-listing materialization), not a single backend counter.")
    }
}

/**
 * The event-time meters panel item — links, never faked numbers (design notes
 * D25, issue #303): each meter is recorded when something happens and lives
 * in the host's metrics system, which the console module does not depend on,
 * so the page links them (to `<metricsPath>/<meter-name>`, the Micrometer
 * metrics-endpoint convention) when the host configured
 * [ConsoleConfig.metricsPath], and names them with a pointer at that knob
 * when it did not. The journal-read numbers — the unknown-side-effects count
 * among them — are the panel items above, never links.
 */
private fun FlowContent.linkedMetersSection(view: MetricsView) {
    h2 { +"Event-time meters" }
    val recorded = "These meters are recorded when something happens — a completed prune batch, a replay-time " +
        "schema mismatch, a first-run step completion — in the host's metrics system, and cannot be " +
        "reconstructed from the journal — "
    p {
        +recorded
        +("follow the links instead of trusting a console-rendered number. Schema mismatches are also visible as " +
            "schemaHash on the run detail page's step rows (drift surfaces through the typed peek's " +
            "PayloadDecodeException); there is no mismatches page — no journal surface exists (D25).")
    }
    if (view.metricsPath == null) {
        p { +LINKED_EVENT_TIME_METERS.joinToString(", ") }
        p {
            +("The console links these meters when the host sets metricsPath on ConsoleConfig — its metrics " +
                "endpoint is host infrastructure the console module cannot guess.")
        }
        return
    }
    LINKED_EVENT_TIME_METERS.forEach { meter ->
        p { a(href = meterHref(view.metricsPath, meter)) { +meter } }
    }
}

/** The item-level 501-equivalent notice — the capabilityNotice wording, rendered in place. */
private fun FlowContent.capabilityMissingNotice(capability: String) {
    p { +"This panel needs a journal implementing $capability — the bound journal does not provide it." }
}
