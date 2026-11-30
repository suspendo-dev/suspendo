package dev.suspendo.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

class ClockSpec : FunSpec({

    test("system clock reads the wall clock") {
        val before = Instant.now()
        val now = Clock.system.now()
        val after = Instant.now()
        (now >= before && now <= after) shouldBe true
    }

    test("is a fun interface — tests and virtual implementations implement it inline") {
        val frozen: Clock = Clock { Instant.parse("2026-11-30T00:00:00Z") }
        frozen.now() shouldBe Instant.parse("2026-11-30T00:00:00Z")
    }
})
