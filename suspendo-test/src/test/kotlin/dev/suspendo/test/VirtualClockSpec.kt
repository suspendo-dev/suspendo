package dev.suspendo.test

import dev.suspendo.core.Clock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration as KotlinDuration

class VirtualClockSpec : FunSpec({

    test("starts at a deterministic instant, not wall time") {
        VirtualClock().now() shouldBe Instant.ofEpochSecond(0)
    }

    test("advanceBy moves the clock forward without any real time passing") {
        val clock = VirtualClock()
        clock.advanceBy(Duration.ofHours(24))
        clock.now() shouldBe Instant.parse("1970-01-02T00:00:00Z")
    }

    test("advances are cumulative") {
        val clock = VirtualClock()
        clock.advanceBy(Duration.ofMinutes(30))
        clock.advanceBy(Duration.ofMinutes(45))
        clock.now() shouldBe Instant.parse("1970-01-01T01:15:00Z")
    }

    test("advanceTo jumps to an explicit instant") {
        val clock = VirtualClock()
        clock.advanceTo(Instant.parse("2026-11-30T12:00:00Z"))
        clock.now() shouldBe Instant.parse("2026-11-30T12:00:00Z")
    }

    test("the virtual clock never moves backwards") {
        val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
        clock.advanceBy(Duration.ofHours(1))
        shouldThrow<IllegalArgumentException> {
            clock.advanceTo(Instant.parse("2025-12-31T00:00:00Z"))
        }
        clock.now() shouldBe Instant.parse("2026-01-01T01:00:00Z")
    }

    test("is a Clock — engine code reads it through the core interface") {
        val virtual = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
        val clock: Clock = virtual
        virtual.advanceBy(Duration.ofSeconds(90))
        clock.now() shouldBe Instant.parse("2026-01-01T00:01:30Z")
    }

    test("advanceBy(kotlin.time.Duration) delegates, rejects negative and non-finite values") {
        val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
        clock.advanceBy(24.hours + 1500.microseconds)
        clock.advanceBy(KotlinDuration.ZERO)
        clock.now() shouldBe Instant.parse("2026-01-02T00:00:00.001500Z")

        shouldThrowExactly<IllegalArgumentException> { clock.advanceBy((-1).hours) }
        for (inf in listOf(KotlinDuration.INFINITE, -KotlinDuration.INFINITE)) {
            shouldThrowExactly<IllegalArgumentException> { clock.advanceBy(inf) }
                .message shouldBe "duration must be finite, got $inf"
        }
        clock.now() shouldBe Instant.parse("2026-01-02T00:00:00.001500Z")
    }
})
