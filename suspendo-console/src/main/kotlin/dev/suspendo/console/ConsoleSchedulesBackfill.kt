package dev.suspendo.console

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import io.ktor.http.Parameters
import io.ktor.server.application.ApplicationCall
import java.time.Duration
import java.time.Instant
import java.time.format.DateTimeParseException

/**
 * The schedules page's backfill outcome and window validation (design notes
 * D25 slice 5, issue #301) — the backfill half of [consoleSchedulesPage],
 * split out like the admin module splits its backfill route
 * (`ScheduleBackfillAdminRoutes`) from its schedule routes.
 *
 * The [BackfillBounds] guardrails surfaced (design notes D16): the 31-day /
 * 1 000-tick defaults stated on the form, the window inputs validated
 * **before** the journal is called — [resolveBackfillWindow] throws with the
 * operator-facing reason, mirroring `ScheduleOpsEvaluator`'s fail-fast, so
 * an invalid window answers its flash with zero side effects — and the
 * claimed ticks rendered ([claimedTicksFlash]) with each tick's workflow id
 * and `scheduledAt`.
 */

/**
 * How many claimed ticks the outcome flash lists in full before summarizing
 * the rest — a flash travels on the redirect target's URL, so a maxed-out
 * [BackfillBounds] claim (1 000 ticks) must not become a giant query string;
 * the total count and the window always render regardless.
 */
private const val MAX_LISTED_TICKS = 5

/**
 * The claimed-ticks outcome: each tick's workflow id and `scheduledAt`,
 * capped at [MAX_LISTED_TICKS]. The journal validates the whole window
 * fail-fast before writing any rows (its KDoc), so a refused window cannot
 * leave headers behind — the remaining `maxTicks` arm (which needs the
 * persisted spec) surfaces as the flash's reason instead of escaping.
 */
internal suspend fun claimedTicksFlash(
    journal: ScheduleJournal,
    id: ScheduleId,
    window: ConsoleBackfillWindow,
): String = try {
    val claimed = journal.backfillSchedule(id, window.from, window.to, window.bounds)
    if (claimed.isEmpty()) {
        "Backfill of '$id' claimed 0 new ticks in [${window.from}, ${window.to}] — " +
            "every tick in the window was already claimed."
    } else {
        "Backfill of '$id' claimed ${claimed.size} tick(s) in [${window.from}, ${window.to}]: " +
            claimed.take(MAX_LISTED_TICKS)
                .joinToString("; ") { tick -> "${tick.workflowId.value} @ ${tick.scheduledAt}" } +
            (if (claimed.size > MAX_LISTED_TICKS) "; …and ${claimed.size - MAX_LISTED_TICKS} more." else ".")
    }
} catch (e: IllegalArgumentException) {
    e.message ?: "invalid backfill window"
}

/** Parsed and validated backfill request window (see [resolveBackfillWindow]). */
internal data class ConsoleBackfillWindow(val from: Instant, val to: Instant, val bounds: BackfillBounds)

/**
 * Parses and validates the whole backfill request shape before the journal is
 * consulted, in the evaluator's fail-fast order: required `from`/`to` ISO-8601
 * instants, the optional `maxWindow` / `maxTicks` [BackfillBounds] overrides,
 * then the window checks — `from` must not be after `to` and the span must not
 * exceed `maxWindow`. Throws [IllegalArgumentException] carrying the
 * operator-facing reason (the evaluator's exact message texts for the window
 * checks).
 */
internal fun resolveBackfillWindow(params: Parameters): ConsoleBackfillWindow {
    val from = parseFormFieldInstant(params, "from")
    val to = parseFormFieldInstant(params, "to")
    val bounds = parseBackfillBounds(params)
    require(!from.isAfter(to)) { "backfill 'from' ($from) must not be after 'to' ($to)" }
    val span = Duration.between(from, to)
    require(span <= bounds.maxWindow) {
        "backfill window [$from, $to] ($span) exceeds maxWindow (${bounds.maxWindow})"
    }
    return ConsoleBackfillWindow(from, to, bounds)
}

/**
 * Parses one required instant form field — the retention/Ktor routes' parse
 * conventions: the failure's message is the operator-facing refusal reason.
 */
private fun parseFormFieldInstant(params: Parameters, name: String): Instant = when {
    params[name].isNullOrBlank() ->
        throw IllegalArgumentException(
            "missing required field '$name' — an ISO-8601 instant, e.g. $name=2026-01-01T00:00:00Z",
        )
    else -> try {
        Instant.parse(params[name])
    } catch (cause: DateTimeParseException) {
        throw IllegalArgumentException(
            "invalid $name '${params[name]}' — expected an ISO-8601 instant (${cause.message})",
        )
    }
}

/**
 * Parses the optional `maxWindow` (an ISO-8601 duration, `java.time.Duration.parse`)
 * and `maxTicks` (a positive integer) overrides of [BackfillBounds]' defaults; the
 * bounds construction itself refuses non-positive values with the data class's own
 * fail-fast message.
 */
private fun parseBackfillBounds(params: Parameters): BackfillBounds {
    val maxWindow: Duration = when {
        params["maxWindow"].isNullOrBlank() -> BackfillBounds.DEFAULT.maxWindow
        else -> try {
            val parsed = Duration.parse(params["maxWindow"])
            require(parsed.isPositive) { "invalid maxWindow '${params["maxWindow"]}' — must be positive" }
            parsed
        } catch (cause: DateTimeParseException) {
            throw IllegalArgumentException(
                "invalid maxWindow '${params["maxWindow"]}' — " +
                    "expected an ISO-8601 duration, e.g. maxWindow=P31D (${cause.message})",
            )
        }
    }
    val rawTicks = params["maxTicks"]
    val maxTicks: Int = when {
        rawTicks.isNullOrBlank() -> BackfillBounds.DEFAULT.maxTicks
        else -> {
            val parsed = requireNotNull(rawTicks.toIntOrNull()) {
                "invalid maxTicks '$rawTicks' — expected a positive integer"
            }
            require(parsed > 0) { "invalid maxTicks '$rawTicks' — expected a positive integer" }
            parsed
        }
    }
    return BackfillBounds(maxWindow = maxWindow, maxTicks = maxTicks)
}
