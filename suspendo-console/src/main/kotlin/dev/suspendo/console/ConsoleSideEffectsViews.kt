package dev.suspendo.console

import dev.suspendo.core.SideEffectRecord
import kotlinx.html.ButtonType
import kotlinx.html.FlowContent
import kotlinx.html.FormMethod
import kotlinx.html.InputType
import kotlinx.html.button
import kotlinx.html.form
import kotlinx.html.h1
import kotlinx.html.hiddenInput
import kotlinx.html.input
import kotlinx.html.p
import kotlinx.html.table
import kotlinx.html.tbody
import kotlinx.html.td
import kotlinx.html.th
import kotlinx.html.thead
import kotlinx.html.tr
import java.time.Duration as JavaDuration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration

/** The side-effects page's href — the list and every resolution form point at it. */
internal fun sideEffectsHref(context: ConsoleContext): String = context.basePath.trimEnd('/') + "/side-effects"

/**
 * One unknown-outcome row's rendered view: the record's identity plus the age
 * column's text and the guardrail callout. The age renders as the admin
 * listing's ISO-8601 duration (`toUnknownDto`'s `age`, clamped at zero the
 * same way); a row without a recorded creation time renders "unknown".
 */
internal data class UnknownSideEffectRow(
    val workflowId: String,
    val stepName: String,
    val idempotencyKey: String,
    val age: String,
    val expired: Boolean,
)

/**
 * Builds one row's view at [now]: the guardrail comparison is the engine's
 * `isKeyExpired` rule verbatim — a key with no creation time is expired too,
 * and the age must strictly exceed [maxKeyAge] to be called out.
 */
internal fun SideEffectRecord.toUnknownRow(now: Instant, maxKeyAge: KotlinDuration?): UnknownSideEffectRow {
    val elapsed = createdAt?.let { JavaDuration.between(it, now) }
    val expired = when {
        maxKeyAge == null -> false
        createdAt == null -> true
        else -> JavaDuration.between(createdAt, now) > maxKeyAge.toJavaDuration()
    }
    return UnknownSideEffectRow(
        workflowId = ref.workflowId.value,
        stepName = ref.name,
        idempotencyKey = idempotencyKey,
        age = elapsed?.let { if (it.isNegative) JavaDuration.ZERO else it }?.toString() ?: "unknown",
        expired = expired,
    )
}

/**
 * The unknown-outcome list body: the D12 evidence queue — one row per
 * `INTENT_RECORDED` side effect (the journal's oldest-first order), the age
 * column with the `maxKeyAge` callout, and the three guarded resolution
 * forms per row.
 */
internal fun FlowContent.unknownSideEffectsBody(context: ConsoleContext, rows: List<UnknownSideEffectRow>) {
    h1 { +"Side effects" }
    p {
        +("Workflows whose side-effect intent is durably recorded but whose remote outcome is unknown (D12). " +
            "Resolve each from out-of-band evidence: complete it with its payload, fail it with a message, " +
            "or clear it for retry.")
    }
    context.sideEffectMaxKeyAge?.let { limit ->
        p {
            +("Keys older than the declared maxKeyAge guardrail (${limit.toJavaDuration()}) are marked — " +
                "the engine refuses to reuse an expired key.")
        }
    }
    if (rows.isEmpty()) {
        p { +"No unknown-outcome side effects are recorded — the D12 evidence queue is empty." }
        return
    }
    table {
        thead { tr { th { +"Workflow" }; th { +"Step" }; th { +"Idempotency key" }; th { +"Age" }; th { +"Resolution" } } }
        tbody {
            rows.forEach { row ->
                tr {
                    td { +row.workflowId }
                    td { +row.stepName }
                    td { +row.idempotencyKey }
                    td { +(row.age + if (row.expired) " — past maxKeyAge" else "") }
                    td { resolutionForms(context, row) }
                }
            }
        }
    }
}

/** One row's three guarded forms: resolve-complete (payload field), resolve-fail (message field), allow-retry. */
private fun FlowContent.resolutionForms(context: ConsoleContext, row: UnknownSideEffectRow) {
    resolveForm(context, row.workflowId, row.stepName, "resolve-complete", "Complete", "payload")
    resolveForm(context, row.workflowId, row.stepName, "resolve-fail", "Fail", "message")
    resolveForm(context, row.workflowId, row.stepName, "allow-retry", "Allow retry", null)
}

/** One resolution form: posts the row's identity, the action verb, and the action's free-text field to the page. */
// LongParameterList: the form's five inputs are the post's field set — the wiring, the row's
// identity, the action verb, the button's label, and the free-text field only two of the three
// actions carry (the queues page's actionForm shape).
@Suppress("LongParameterList")
private fun FlowContent.resolveForm(
    context: ConsoleContext,
    workflowId: String,
    stepName: String,
    action: String,
    label: String,
    field: String?,
) {
    form(action = sideEffectsHref(context), classes = "action") {
        method = FormMethod.post
        hiddenInput(name = "workflowId") { attributes["value"] = workflowId }
        hiddenInput(name = "stepName") { attributes["value"] = stepName }
        hiddenInput(name = "action") { attributes["value"] = action }
        field?.let { name -> input(type = InputType.text, name = name) }
        button(type = ButtonType.submit) { +label }
    }
}
