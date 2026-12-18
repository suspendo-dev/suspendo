package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant

/**
 * The issue-#287 [RunListFilter] value rules: defaulted fields reproduce the
 * unfiltered listing request, the cursor and the cap carry through as given,
 * and a non-positive [RunListFilter.limit] fails fast with
 * [IllegalArgumentException] naming the parameter (the #136 convention) —
 * at construction, so a backend can trust the filter it receives.
 */
class RunListFilterSpec : FunSpec({

    test("the default filter is fully unfiltered") {
        val filter = RunListFilter()
        filter.since.shouldBeNull()
        filter.limit.shouldBeNull()
        filter shouldBe RunListFilter(since = null, limit = null)
    }

    test("the cursor and the cap carry through as given") {
        val since = Instant.parse("2026-01-01T00:00:00Z")
        val filter = RunListFilter(since = since, limit = 25)
        filter.since shouldBe since
        filter.limit shouldBe 25
    }

    test("a non-positive limit fails fast naming the parameter and the value") {
        shouldThrow<IllegalArgumentException> { RunListFilter(limit = 0) }
            .message.shouldContain("limit")
        shouldThrow<IllegalArgumentException> { RunListFilter(limit = -1) }
            .message.shouldContain("-1")
    }
})
