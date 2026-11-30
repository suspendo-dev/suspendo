package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepStatus
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * The journal row → protocol outcome mapping (the same mapping
 * [JournalRow.toOutcome] performs on every [SqliteJournal.lookup]) is
 * unit-testable without a database.
 */
class SqliteJournalRowMappingSpec : FunSpec({

    test("a COMPLETED row maps to its recorded payload") {
        JournalRow(StepStatus.COMPLETED.name, """{"n":1}""", null, null).toOutcome() shouldBe
            StepOutcome.Completed("""{"n":1}""")
    }

    test("a FAILED row maps to message, retryability and attempt") {
        JournalRow(StepStatus.FAILED.name, null, "smtp down", true, 3).toOutcome() shouldBe
            StepOutcome.Failed("smtp down", retryable = true, attempt = 3)
    }

    test("a null retryable flag maps to not-retryable") {
        JournalRow(StepStatus.FAILED.name, null, "boom", null, 2).toOutcome() shouldBe
            StepOutcome.Failed("boom", retryable = false, attempt = 2)
    }

    test("a RUNNING row has no outcome yet") {
        JournalRow(StepStatus.RUNNING.name, null, null, null).toOutcome() shouldBe null
    }

    test("an unknown status is a corrupt journal — loud failure") {
        shouldThrow<IllegalStateException> {
            JournalRow("PAUSED", null, null, null).toOutcome()
        }.message shouldBe "corrupt journal row: unknown status 'PAUSED'"
    }
})
