package dev.suspendo.console

import dev.suspendo.core.Clock
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.TriggerScheduleResult
import io.ktor.server.application.ApplicationCall
import io.ktor.server.html.respondHtml
import io.ktor.http.Parameters
import io.ktor.server.request.receiveParameters
import kotlinx.html.FlowContent
import kotlinx.html.FormEncType
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.h2
import kotlinx.html.input
import kotlinx.html.label
import kotlinx.html.p
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr

/**
 * The console's schedules page (design notes D25 slice 5, issue #301): the
 * persisted-schedule list (status, next-due, last-fired, active run — the
 * admin `ScheduleRecordDto` fields), the pause/resume/trigger forms with
 * every typed outcome rendered as the flash message, and backfill served
 * from [ScheduleJournal.backfillSchedule] with the `BackfillBounds`
 * guardrails surfaced (the 31-day / 1 000-tick defaults stated on the form,
 * the window inputs validated **before** the journal is called — mirroring
 * `ScheduleOpsEvaluator`'s fail-fast, so an invalid window answers its flash
 * with zero side effects — and the claimed ticks rendered with their
 * workflow id and `scheduledAt`).
 *
 * The journal is read through the [ScheduleJournal] capability directly —
 * the same cast the schedule admin routes perform; the console is their
 * sibling, never their client.
 */
internal val consoleSchedulesPage = ConsolePage(
    id = "schedules",
    title = "Schedules",
    path = "schedules",
    requiredCapability = ScheduleJournal::class,
    handle = { context ->
        val schedules = (context.journal as ScheduleJournal).listSchedules()
        respondHtml { consoleLayout(context) { schedulesBody(context, schedules) } }
    },
    handlePost = { context -> handleScheduleAction(context) },
)

/** The page body: the schedule listing, then the action and backfill forms. */
private fun FlowContent.schedulesBody(context: ConsoleContext, schedules: List<ScheduleRecord>) {
    h1 { +"Schedules" }
    if (schedules.isEmpty()) {
        p { +"No schedules persisted." }
    } else {
        table {
            thead {
                tr {
                    th { +"Id" }
                    th { +"Trigger" }
                    th { +"Zone" }
                    th { +"Status" }
                    th { +"Overlap" }
                    th { +"Next due" }
                    th { +"Last fired" }
                    th { +"Active run" }
                }
            }
            tbody {
                schedules.forEach { record ->
                    tr {
                        td { +record.spec.id.value }
                        td {
                            +(when (val trigger = record.spec.trigger) {
                                is ScheduleTrigger.Cron -> "cron '${trigger.expression}'"
                                is ScheduleTrigger.OneShot -> "one-shot at ${trigger.fireAt}"
                            })
                        }
                        td { +record.spec.zone.id }
                        td { +record.status.name }
                        td { +record.spec.overlap.name }
                        td { +(record.nextDueAt?.toString() ?: "-") }
                        td { +(record.lastFiredAt?.toString() ?: "-") }
                        td { +(record.activeWorkflowId?.value ?: "-") }
                    }
                }
            }
        }
    }
    h2 { +"Pause, resume, or trigger" }
    actionForm(context, suffix = "pause", label = "Pause")
    actionForm(context, suffix = "resume", label = "Resume")
    actionForm(context, suffix = "trigger", label = "Trigger now")
    h2 { +"Backfill" }
    backfillForm(context)
}

/** One schedule-id form post (pause, resume, trigger) targeting the page. */
private fun FlowContent.actionForm(context: ConsoleContext, suffix: String, label: String) {
    form(
        action = context.href(consoleSchedulesPage),
        encType = FormEncType.applicationXWwwFormUrlEncoded,
        method = FormMethod.post,
    ) {
        label { +"Schedule id" }
        input(InputType.hidden, name = "action") { value = suffix }
        input(InputType.text, name = "scheduleId") { attributes["placeholder"] = "schedule id" }
        input(InputType.submit) { value = label }
    }
}

/**
 * The backfill form: the inclusive `[from, to]` window with the optional
 * `BackfillBounds` overrides, and the guardrails themselves surfaced — the
 * 31-day / 1 000-tick defaults and the refuse-before-write promise.
 */
private fun FlowContent.backfillForm(context: ConsoleContext) {
    form(
        action = context.href(consoleSchedulesPage),
        encType = FormEncType.applicationXWwwFormUrlEncoded,
        method = FormMethod.post,
    ) {
        input(InputType.hidden, name = "action") { value = "backfill" }
        label { +"Schedule id" }
        input(InputType.text, name = "scheduleId") { attributes["placeholder"] = "schedule id" }
        label { +"From" }
        input(InputType.text, name = "from") { attributes["placeholder"] = "from, e.g. 2026-01-01T00:00:00Z" }
        label { +"To" }
        input(InputType.text, name = "to") { attributes["placeholder"] = "to, e.g. 2026-01-02T00:00:00Z" }
        label { +"Max window" }
        input(InputType.text, name = "maxWindow") { attributes["placeholder"] = "maxWindow, default P31D" }
        label { +"Max ticks" }
        input(InputType.text, name = "maxTicks") { attributes["placeholder"] = "maxTicks, default 1000" }
        input(InputType.hidden, name = "action") { value = "backfill" }
        input(InputType.submit) { value = "Backfill" }
    }
    p {
        +"Claims the schedule's historical ticks in the inclusive [from, to] window. "
        +"Guardrails (BackfillBounds): the window spans at most 31 days and claims at most 1 000 ticks "
        +"(override with maxWindow / maxTicks). An out-of-order or oversized window is refused "
        +"before anything is written; already-claimed ticks are deduplicated."
    }
}

/** The page's single form post: the `action` field dispatches pause/resume/trigger/backfill. */
private suspend fun ApplicationCall.handleScheduleAction(context: ConsoleContext) {
    val form = receiveParameters()
    when (form["action"].orEmpty()) {
        "pause" -> scheduleActionPosted(context, action = "pause", form = form) { pauseSchedule(it) }
        "resume" -> scheduleActionPosted(context, action = "resume", form = form) {
            resumeSchedule(it, Clock.system.now())
        }
        "trigger" -> triggerPosted(context, form = form)
        "backfill" -> backfillPosted(context, form = form)
        else -> respondSeeOther(context.href(consoleSchedulesPage), flash = "unsupported schedule action")
    }
}

/**
 * The pause/resume form post: the [action]'s boolean answer mapped the
 * schedule admin route's way — applied, unknown id (a second lookup tells a
 * refusal against a missing row from one against a wrong status), or the
 * wrong-status refusal — each as the flash on the redirect back to the page.
 */
@Suppress("LongParameterList") // the form travels with the action it belongs to
private suspend fun ApplicationCall.scheduleActionPosted(
    context: ConsoleContext,
    action: String,
    form: Parameters,
    op: suspend ScheduleJournal.(ScheduleId) -> Boolean,
) {
    val rawId = form["scheduleId"].orEmpty()
    if (rawId.isBlank()) {
        respondSeeOther(context.href(consoleSchedulesPage), flash = "scheduleId must not be blank")
        return
    }
    val journal = context.journal as ScheduleJournal
    val id = ScheduleId(rawId)
    // The schedule-action mapping's status echo: pause → paused, resume → resumed.
    val outcomeStatus = if (action == "pause") "paused" else "resumed"
    val flash = when {
        journal.op(id) -> "Schedule '$id' $outcomeStatus."
        journal.lookupSchedule(id) == null -> "No schedule with id '$id' — nothing was changed."
        else -> "Schedule '$id' cannot transition via $action from its current status."
    }
    respondSeeOther(context.href(consoleSchedulesPage), flash = flash)
}

/** The trigger form post: every [TriggerScheduleResult] arm rendered as the flash. */
private suspend fun ApplicationCall.triggerPosted(context: ConsoleContext, form: Parameters) {
    val rawId = form["scheduleId"].orEmpty()
    if (rawId.isBlank()) {
        respondSeeOther(context.href(consoleSchedulesPage), flash = "scheduleId must not be blank")
        return
    }
    val journal = context.journal as ScheduleJournal
    val flash = when (val result = journal.triggerSchedule(ScheduleId(rawId), Clock.system.now())) {
        is TriggerScheduleResult.Triggered ->
            "Schedule '$rawId' triggered — run '${result.claimed.workflowId.value}' claimed " +
                "for ${result.claimed.scheduledAt}."
        TriggerScheduleResult.NotFound ->
            "No schedule with id '$rawId' — nothing was changed."
        is TriggerScheduleResult.NotActive ->
            "Schedule '$rawId' cannot be triggered from status ${result.status}."
        is TriggerScheduleResult.OverlapSkipped ->
            "Schedule '$rawId' already has active run '${result.activeWorkflowId.value}' " +
                "(overlap policy SKIP)."
        is TriggerScheduleResult.AlreadyTriggered ->
            "Tick '${result.workflowId.value}' for schedule '$rawId' has already been triggered."
    }
    respondSeeOther(context.href(consoleSchedulesPage), flash = flash)
}

/**
 * The backfill form post: the window is parsed and validated **before** the
 * journal is consulted — an invalid window answers its flash with zero side
 * effects, not even the `404` lookup read (`ScheduleOpsEvaluator`'s
 * fail-fast mirrored route-side). On a valid window the lookup runs before
 * the claim, and the claim renders the claimed ticks (the journal's own
 * window re-check, whose `maxTicks` arm needs the persisted spec, surfaces
 * as the flash's reason instead of escaping).
 */
private suspend fun ApplicationCall.backfillPosted(context: ConsoleContext, form: Parameters) {
    val params = form
    val rawId = params["scheduleId"].orEmpty()
    if (rawId.isBlank()) {
        respondSeeOther(context.href(consoleSchedulesPage), flash = "scheduleId must not be blank")
        return
    }
    // The window is parsed and validated before the journal is consulted — an
    // invalid window answers its flash with zero side effects, not even the
    // 404 lookup read.
    val window = try {
        resolveBackfillWindow(params)
    } catch (e: IllegalArgumentException) {
        respondSeeOther(context.href(consoleSchedulesPage), flash = e.message ?: "invalid backfill request")
        return
    }
    val journal = context.journal as ScheduleJournal
    val id = ScheduleId(rawId)
    val flash = when {
        journal.lookupSchedule(id) == null ->
            "No schedule with id '$rawId' — nothing was changed."
        else -> claimedTicksFlash(journal, id, window)
    }
    respondSeeOther(context.href(consoleSchedulesPage), flash = flash)
}
