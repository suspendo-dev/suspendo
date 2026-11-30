package dev.suspendo.test

import dev.suspendo.core.Clock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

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
})
