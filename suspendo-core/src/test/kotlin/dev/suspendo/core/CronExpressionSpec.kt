package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset

/**
 * Unit tests for [CronExpression] (design notes, D16): 5-field parsing,
 * validation, Vixie DOM/DOW rules, leap years, IANA timezones, and DST
 * spring-forward/fall-back semantics.
 */
class CronExpressionSpec : FunSpec({

    val utc = ZoneOffset.UTC
    val ny = ZoneId.of("America/New_York")

    test("parses wildcards, steps, ranges, lists, and Sunday as both 0 and 7") {
        val every15 = CronExpression.parse("*/15 * * * *")
        every15.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-01T00:15:00Z")
        every15.nextAfter(Instant.parse("2026-01-01T00:14:59Z"), utc) shouldBe Instant.parse("2026-01-01T00:15:00Z")
        every15.previousOrEqual(Instant.parse("2026-01-01T00:29:59Z"), utc) shouldBe Instant.parse("2026-01-01T00:15:00Z")

        val weekdayHours = CronExpression.parse("5,35 9-17/4 * * 1-5")
        // 2026-01-02 is Friday; 2026-01-03 is Saturday; 2026-01-05 is Monday
        weekdayHours.nextAfter(Instant.parse("2026-01-02T17:35:00Z"), utc) shouldBe Instant.parse("2026-01-05T09:05:00Z")
        weekdayHours.previousOrEqual(Instant.parse("2026-01-04T12:00:00Z"), utc) shouldBe Instant.parse("2026-01-02T17:35:00Z")

        // Sunday as 7 equals Sunday as 0 (2026-01-04 is Sunday)
        val sunZero = CronExpression.parse("0 12 * * 0")
        val sunSeven = CronExpression.parse("0 12 * * 7")
        sunZero.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-04T12:00:00Z")
        sunSeven.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-04T12:00:00Z")
    }

    test("handles month rollovers, start-step, Vixie DOM-or-DOW union, leap day, and impossible dates") {
        val startStep = CronExpression.parse("10/20 0 1 1,6 *")
        startStep.nextAfter(Instant.parse("2026-01-01T00:50:00Z"), utc) shouldBe Instant.parse("2026-06-01T00:10:00Z")
        startStep.nextAfter(Instant.parse("2026-06-01T00:50:00Z"), utc) shouldBe Instant.parse("2027-01-01T00:10:00Z")
        startStep.previousOrEqual(Instant.parse("2026-03-01T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-01T00:50:00Z")
        startStep.previousOrEqual(Instant.parse("2026-01-01T00:05:00Z"), utc) shouldBe Instant.parse("2025-06-01T00:50:00Z")

        // Vixie rule: DOM=15 OR DOW=Sunday (2026-01-04 is Sunday, 2026-01-15 is Thursday)
        val union = CronExpression.parse("0 0 15 * 0")
        union.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-04T00:00:00Z")
        union.nextAfter(Instant.parse("2026-01-11T00:00:00Z"), utc) shouldBe Instant.parse("2026-01-15T00:00:00Z")

        // Leap year Feb 29 (2028)
        val leapDay = CronExpression.parse("0 0 29 2 *")
        leapDay.nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc) shouldBe Instant.parse("2028-02-29T00:00:00Z")

        // Impossible calendar date Feb 31 returns null cleanly
        CronExpression.parse("0 0 31 2 *").nextAfter(Instant.parse("2026-01-01T00:00:00Z"), utc).shouldBeNull()
        CronExpression.parse("0 0 31 2 *").previousOrEqual(Instant.parse("2026-01-01T00:00:00Z"), utc).shouldBeNull()
    }

    test("DST spring-forward nonexistent wall time advances past the gap in America/New_York") {
        // 2026-03-08: 02:00 EST (-05:00) jumps to 03:00 EDT (-04:00); 02:30 does not exist
        val cron = CronExpression.parse("30 2 * * *")
        val beforeGap = Instant.parse("2026-03-08T06:00:00Z") // 01:00 EST
        val resolved = cron.nextAfter(beforeGap, ny).shouldNotBeNull()
        // ZonedDateTime.of(2026-03-08 02:30, NY) -> 2026-03-08T03:30-04:00 = 07:30Z
        resolved shouldBe Instant.parse("2026-03-08T07:30:00Z")
        // Next tick after the gap firing is the following day at 02:30 EDT (06:30Z)
        cron.nextAfter(resolved, ny) shouldBe Instant.parse("2026-03-09T06:30:00Z")
    }

    test("DST fall-back ambiguous wall time fires ONCE on the earlier offset and never twice") {
        // 2026-11-01: 02:00 EDT (-04:00) falls back to 01:00 EST (-05:00)
        // 01:30 occurs at 05:30Z (-04:00, earlier) and 06:30Z (-05:00, later)
        val cron = CronExpression.parse("30 1 * * *")
        val beforeOverlap = Instant.parse("2026-11-01T04:00:00Z") // 00:00 EDT

        val firstFire = cron.nextAfter(beforeOverlap, ny).shouldNotBeNull()
        firstFire shouldBe Instant.parse("2026-11-01T05:30:00Z") // earlier offset (-04:00)

        // Advancing from either the first firing OR inside the second pass must skip to next day
        val nextDay = Instant.parse("2026-11-02T06:30:00Z") // 01:30 EST (-05:00)
        cron.nextAfter(firstFire, ny) shouldBe nextDay
        cron.nextAfter(Instant.parse("2026-11-01T06:15:00Z"), ny) shouldBe nextDay

        // previousOrEqual during the second pass resolves to the single earlier-offset firing
        cron.previousOrEqual(Instant.parse("2026-11-01T06:15:00Z"), ny) shouldBe firstFire
    }

    test("rejects malformed cron expressions with clear IllegalArgumentException messages") {
        listOf(
            "",
            "* * * *",
            "* * * * * *",
            "60 * * * *",
            "* 24 * * *",
            "* * 0 * *",
            "* * * 13 *",
            "* * * * 8",
            "*/0 * * * *",
            "*/-1 * * * *",
            "*/abc * * * *",
            "10-5 * * * *",
            "1,,2 * * * *",
            "foo * * * *",
        ).forEach { invalid ->
            shouldThrow<IllegalArgumentException> { CronExpression.parse(invalid) }
        }
    }
})
