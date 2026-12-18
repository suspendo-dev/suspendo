package dev.suspendo.console

import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.a
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.hiddenInput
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
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/** The queues page's href — every queue view, filter, and action form points at it. */
private fun queuesHref(context: ConsoleContext): String = context.basePath.trimEnd('/') + "/queues"

/** One queue's items view href, carrying the queue's name as the `queue` query parameter. */
internal fun itemsHref(context: ConsoleContext, queueName: String): String =
    queuesHref(context) + "?queue=" +
        URLEncoder.encode(queueName, StandardCharsets.UTF_8).replace("+", "%20")

/** The spec-list body: one summary row per registered queue spec, linking to its items view. */
internal fun FlowContent.specListBody(context: ConsoleContext, summaries: List<QueueSummary>) {
    h1 { +"Queues" }
    if (summaries.isEmpty()) {
        p { +"No queues are registered on this host — declare queue specs on ConsoleConfig to add one." }
        return
    }
    table {
        thead { tr { th { +"Queue" }; th { +"Pending depth" }; th { +"Dead" } } }
        tbody {
            summaries.forEach { summary ->
                tr {
                    td { a(href = itemsHref(context, summary.name)) { +summary.name } }
                    td { +summary.depth.toString() }
                    td { +summary.dead.toString() }
                }
            }
        }
    }
}

/** One queue's items view: the status filter, the bounded table, and the per-row action forms. */
// LongParameterList: the render's four inputs are the view's actual shape — the
// console wiring, the selected queue, its parsed filter, and the fetched rows.
@Suppress("LongParameterList")
internal fun FlowContent.itemsBody(
    context: ConsoleContext,
    queueName: String,
    query: ItemsQuery,
    items: List<QueueItemRecord>,
) {
    h1 { +"Queue '$queueName'" }
    statusFilter(context, queueName, query)
    if (items.isEmpty()) {
        p { +"No queue items match this view." }
        return
    }
    table {
        thead { tr { th { +"Item" }; th { +"Status" }; th { +"Attempts" }; th { +"Action" } } }
        tbody {
            items.forEach { record ->
                tr {
                    td { +record.itemId.toString() }
                    td { +record.status.name }
                    td { +record.attempts.toString() }
                    td {
                        // The console never shows a button it cannot back: requeue
                        // only from the requeueable terminal states, dead-letter
                        // only from the states where it is not a no-op.
                        when (record.status) {
                            QueueItemStatus.FAILED, QueueItemStatus.DEAD ->
                                actionForm(context, record, "requeue", "Requeue")
                            QueueItemStatus.PENDING, QueueItemStatus.RUNNING ->
                                actionForm(context, record, "dead-letter", "Dead-letter")
                            QueueItemStatus.COMPLETED -> Unit
                        }
                    }
                }
            }
        }
    }
}

/** The get-form filter: exact status name (blank = all) and the backend-applied limit. */
private fun FlowContent.statusFilter(context: ConsoleContext, queueName: String, query: ItemsQuery) {
    form(action = itemsHref(context, queueName), classes = "filter") {
        method = FormMethod.get
        hiddenInput(name = "queue") { attributes["value"] = queueName }
        label { +"Status " }
        select {
            attributes["name"] = "status"
            option {
                attributes["value"] = ""
                if (query.status == null) attributes["selected"] = "selected"
                +"All statuses"
            }
            QueueItemStatus.entries.forEach { candidate ->
                option {
                    attributes["value"] = candidate.name
                    if (candidate == query.status) attributes["selected"] = "selected"
                    +candidate.name
                }
            }
        }
        label { +"Limit " }
        input(type = InputType.number, name = "limit") { attributes["value"] = query.limit.toString() }
        button(type = ButtonType.submit) { +"Apply" }
    }
}

/** One row's operator form: posts queue, item id, and the action verb to the page. */
// LongParameterList: the form's four inputs are the post's field set — the wiring,
// the item's row, the action verb, and the button's label.
@Suppress("LongParameterList")
private fun FlowContent.actionForm(context: ConsoleContext, record: QueueItemRecord, action: String, label: String) {
    form(action = queuesHref(context), classes = "action") {
        method = FormMethod.post
        hiddenInput(name = "queue") { attributes["value"] = record.queueName }
        hiddenInput(name = "itemId") { attributes["value"] = record.itemId.value.toString() }
        hiddenInput(name = "action") { attributes["value"] = action }
        button(type = ButtonType.submit) { +label }
    }
}

/** The refusal/not-found notice body — the queues page's rendered error state. */
internal fun FlowContent.queueNoticeBody(message: String) {
    h1 { +"Queues" }
    p { +message }
}
