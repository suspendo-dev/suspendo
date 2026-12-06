package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/** Pure-JVM unit tests for the row-to-outcome mapping (no Docker required). */
class JournalRowMappingSpec : FunSpec({

    test("a COMPLETED row maps to Completed with its payload") {
        JournalRow("COMPLETED", """{"amount": 42}""", null, null)
            .toOutcome() shouldBe StepOutcome.Completed("""{"amount": 42}""")
    }

    test("a COMPLETED row with null payload maps to Completed(null)") {
        JournalRow("COMPLETED", null, null, null).toOutcome() shouldBe StepOutcome.Completed(null)
    }

    test("a FAILED row maps to Failed with message, retryability, and attempt") {
        JournalRow("FAILED", null, "smtp down", true, attempt = 3)
            .toOutcome() shouldBe StepOutcome.Failed("smtp down", retryable = true, attempt = 3)
    }

    test("a FAILED row with null retryable maps to non-retryable") {
        JournalRow("FAILED", null, null, null).toOutcome() shouldBe StepOutcome.Failed(null, false)
    }

    test("a RUNNING row has no outcome yet") {
        JournalRow("RUNNING", null, null, null).toOutcome().shouldBeNull()
    }

    test("an unknown status is a corrupt journal row and fails loudly") {
        val error = shouldThrow<IllegalStateException> {
            JournalRow("PAUSED", null, null, null).toOutcome()
        }
        error.message shouldBe "corrupt journal row: unknown status 'PAUSED'"
    }

    test("a null status is a corrupt journal row too — never a silent null") {
        val error = shouldThrow<IllegalStateException> {
            JournalRow(null, null, null, null).toOutcome()
        }
        error.message shouldBe "corrupt journal row: unknown status 'null'"
    }
})
