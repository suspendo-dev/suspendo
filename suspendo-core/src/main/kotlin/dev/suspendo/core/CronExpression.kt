package dev.suspendo.core

import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/**
 * Standard 5-field cron expression (`minute hour day-of-month month day-of-week`)
 * evaluated with [ZonedDateTime] DST semantics (design notes, D16).
 *
 * Supported syntax per field: wildcards (`*`), stepped wildcards (`*&#47;step`),
 * single values (`value`), stepped values (`value/step`), ranges (`start-end`),
 * stepped ranges (`start-end/step`), and comma-separated lists. Day-of-week accepts
 * `0..7` where both `0` and `7` represent Sunday. When both day-of-month and
 * day-of-week are restricted (neither is `*`), a date matches if either field
 * matches (standard Vixie cron rule).
 *
 * DST handling: candidate wall times resolve via [ZonedDateTime.of], so nonexistent
 * spring-forward wall times advance past the gap and ambiguous fall-back wall times
 * resolve to the earlier offset once and never fire twice.
 */
public class CronExpression private constructor(
    /** Canonical trimmed 5-field expression string. */
    public val expression: String,
    private val fields: CronFields,
) {

    /**
     * Returns the first firing instant strictly after [after] in [zone], or `null`
     * if no calendar date matches within the search horizon (e.g. February 31).
     */
    public fun nextAfter(after: Instant, zone: ZoneId): Instant? {
        var candidate = after.atZone(zone).toLocalDateTime()
            .truncatedTo(ChronoUnit.MINUTES)
            .plusMinutes(1)
        val maxYear = candidate.year + MAX_SEARCH_YEARS
        while (candidate.year <= maxYear) {
            val adjusted = fields.advanceToMatch(candidate)
            if (adjusted != candidate) {
                candidate = adjusted
                continue
            }
            val resolved = ZonedDateTime.of(candidate, zone).toInstant()
            if (resolved.isAfter(after)) return resolved
            candidate = candidate.plusMinutes(1)
        }
        return null
    }

    /**
     * Returns the latest firing instant at or before [atOrBefore] in [zone], or `null`
     * if no calendar date matches within the search horizon.
     */
    public fun previousOrEqual(atOrBefore: Instant, zone: ZoneId): Instant? {
        val local = atOrBefore.atZone(zone).toLocalDateTime().truncatedTo(ChronoUnit.MINUTES)
        val overlapEnd = zone.rules.getTransition(local)
            ?.takeIf { it.isOverlap }
            ?.dateTimeBefore
            ?.minusMinutes(1)
        var candidate = if (overlapEnd != null && overlapEnd.isAfter(local)) overlapEnd else local
        val minYear = candidate.year - MAX_SEARCH_YEARS
        while (candidate.year >= minYear) {
            val adjusted = fields.retreatToMatch(candidate)
            if (adjusted != candidate) {
                candidate = adjusted
                continue
            }
            val resolved = ZonedDateTime.of(candidate, zone).toInstant()
            if (!resolved.isAfter(atOrBefore)) return resolved
            candidate = candidate.minusMinutes(1)
        }
        return null
    }

    override fun equals(other: Any?): Boolean = other is CronExpression && expression == other.expression

    override fun hashCode(): Int = expression.hashCode()

    override fun toString(): String = "CronExpression($expression)"

    public companion object {
        private const val FIELD_COUNT = 5
        private const val MAX_MINUTE = 59
        private const val MAX_HOUR = 23
        private const val MIN_DOM = 1
        private const val MAX_DOM = 31
        private const val MIN_MONTH = 1
        private const val MAX_MONTH = 12
        private const val MAX_DOW = 7
        private const val DAYS_IN_WEEK = 7
        private const val MAX_SEARCH_YEARS = 8

        /** Parses and validates a standard 5-field cron expression. */
        public fun parse(raw: String): CronExpression {
            val fields = raw.trim().split(Regex("\\s+"))
            require(fields.size == FIELD_COUNT && fields.none(String::isEmpty)) {
                "Cron expression must have exactly 5 fields (minute hour dom month dow), got '$raw'"
            }
            val minutes = CronField(parseField(fields[0], FieldSpec(0..MAX_MINUTE, "minute")), fields[0] != "*")
            val hours = CronField(parseField(fields[1], FieldSpec(0..MAX_HOUR, "hour")), fields[1] != "*")
            val dom = CronField(parseField(fields[2], FieldSpec(MIN_DOM..MAX_DOM, "day-of-month")), fields[2] != "*")
            val months = CronField(parseField(fields[3], FieldSpec(MIN_MONTH..MAX_MONTH, "month")), fields[3] != "*")
            val rawDow = parseField(fields[4], FieldSpec(0..MAX_DOW, "day-of-week"))
            val normalizedDow = BooleanArray(DAYS_IN_WEEK) { idx -> rawDow[idx] || (idx == 0 && rawDow[MAX_DOW]) }
            val dow = CronField(normalizedDow, fields[4] != "*")
            return CronExpression(
                expression = fields.joinToString(" "),
                fields = CronFields(minutes, hours, dom, months, dow),
            )
        }
    }
}

private class CronField(val bits: BooleanArray, val restricted: Boolean) {
    operator fun get(index: Int): Boolean = bits[index]

    fun nextFrom(from: Int, max: Int): Int {
        for (i in from..max) {
            if (bits[i]) return i
        }
        return -1
    }

    fun prevFrom(from: Int, min: Int): Int {
        for (i in from downTo min) {
            if (bits[i]) return i
        }
        return -1
    }
}

private data class FieldSpec(val bounds: IntRange, val label: String)

private data class CronFields(
    private val minutes: CronField,
    private val hours: CronField,
    private val daysOfMonth: CronField,
    private val months: CronField,
    private val daysOfWeek: CronField,
) {
    fun advanceToMatch(current: LocalDateTime): LocalDateTime = when {
        !months[current.monthValue] -> nextMonthStart(current)
        !matchesDay(current.toLocalDate()) -> current.toLocalDate().plusDays(1).atStartOfDay()
        !hours[current.hour] -> nextHourStart(current)
        !minutes[current.minute] -> {
            val next = minutes.nextFrom(current.minute + 1, 59)
            if (next != -1) current.withMinute(next) else current.plusHours(1).withMinute(0)
        }
        else -> current
    }

    fun retreatToMatch(current: LocalDateTime): LocalDateTime = when {
        !months[current.monthValue] -> prevMonthEnd(current)
        !matchesDay(current.toLocalDate()) -> current.toLocalDate().minusDays(1).atTime(23, 59)
        !hours[current.hour] -> prevHourEnd(current)
        !minutes[current.minute] -> {
            val prev = minutes.prevFrom(current.minute - 1, 0)
            if (prev != -1) current.withMinute(prev) else current.minusHours(1).withMinute(59)
        }
        else -> current
    }

    private fun matchesDay(date: LocalDate): Boolean {
        val domMatch = daysOfMonth[date.dayOfMonth]
        val dowMatch = daysOfWeek[date.dayOfWeek.value % 7]
        return if (daysOfMonth.restricted && daysOfWeek.restricted) domMatch || dowMatch else domMatch && dowMatch
    }

    private fun nextMonthStart(current: LocalDateTime): LocalDateTime {
        val next = months.nextFrom(current.monthValue + 1, 12)
        return if (next != -1) {
            LocalDateTime.of(current.year, next, 1, 0, 0)
        } else {
            LocalDateTime.of(current.year + 1, months.nextFrom(1, 12), 1, 0, 0)
        }
    }

    private fun nextHourStart(current: LocalDateTime): LocalDateTime {
        val next = hours.nextFrom(current.hour + 1, 23)
        return if (next != -1) current.toLocalDate().atTime(next, 0) else current.toLocalDate().plusDays(1).atStartOfDay()
    }

    private fun prevMonthEnd(current: LocalDateTime): LocalDateTime {
        val prev = months.prevFrom(current.monthValue - 1, 1)
        val ym = if (prev != -1) YearMonth.of(current.year, prev) else YearMonth.of(current.year - 1, months.prevFrom(12, 1))
        return ym.atEndOfMonth().atTime(23, 59)
    }

    private fun prevHourEnd(current: LocalDateTime): LocalDateTime {
        val prev = hours.prevFrom(current.hour - 1, 0)
        return if (prev != -1) current.toLocalDate().atTime(prev, 59) else current.toLocalDate().minusDays(1).atTime(23, 59)
    }
}

private fun parseField(token: String, spec: FieldSpec): BooleanArray {
    val result = BooleanArray(spec.bounds.last + 1)
    val parts = token.split(',')
    require(parts.none(String::isEmpty)) { "Empty segment in cron ${spec.label} field '$token'" }
    for (part in parts) {
        applyCronSegment(part, spec, result)
    }
    require(result.any { it }) { "Cron ${spec.label} field '$token' matches no values" }
    return result
}

private fun applyCronSegment(segment: String, spec: FieldSpec, target: BooleanArray) {
    val slashIdx = segment.indexOf('/')
    val (rangePart, step) = if (slashIdx >= 0) {
        val stepRaw = segment.substring(slashIdx + 1)
        val parsedStep = stepRaw.toIntOrNull()
            ?: throw IllegalArgumentException("Invalid step '$stepRaw' in cron ${spec.label} field '$segment'")
        require(parsedStep > 0) { "Step must be positive in cron ${spec.label} field '$segment', got $parsedStep" }
        segment.substring(0, slashIdx) to parsedStep
    } else {
        segment to 1
    }
    val range = parseCronRange(rangePart, spec, slashIdx >= 0)
    var value = range.first
    while (value <= range.last) {
        target[value] = true
        value += step
    }
}

private fun parseCronRange(rangePart: String, spec: FieldSpec, hasStep: Boolean): IntRange {
    if (rangePart == "*") return spec.bounds
    val dashIdx = rangePart.indexOf('-')
    if (dashIdx >= 0) {
        val start = parseCronInt(rangePart.substring(0, dashIdx), spec)
        val end = parseCronInt(rangePart.substring(dashIdx + 1), spec)
        require(start <= end) { "Range start ($start) exceeds end ($end) in cron ${spec.label} field '$rangePart'" }
        return start..end
    }
    val single = parseCronInt(rangePart, spec)
    return if (hasStep) single..spec.bounds.last else single..single
}

private fun parseCronInt(raw: String, spec: FieldSpec): Int {
    val value = raw.toIntOrNull()
        ?: throw IllegalArgumentException("Invalid integer '$raw' in cron ${spec.label} field")
    require(value in spec.bounds) { "Value $value out of range ${spec.bounds} in cron ${spec.label} field" }
    return value
}
