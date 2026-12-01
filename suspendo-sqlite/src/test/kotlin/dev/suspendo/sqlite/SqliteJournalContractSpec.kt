package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractJournalContract
import io.kotest.matchers.shouldBe

/**
 * The shared step journal protocol contract (design notes D3/D13) against an
 * in-memory SQLite database, plus the backend-specific assertion that SQLite
 * stores payloads verbatim as TEXT (timer contract cases live in
 * [SqliteJournalTimerSpec]).
 */
class SqliteJournalContractSpec : AbstractJournalContract({ SqliteJournal("jdbc:sqlite::memory:") }) {
    init {
        test("payload formatting is preserved verbatim as TEXT without JSON normalization") {
            SqliteJournal("jdbc:sqlite::memory:").use { journal ->
                val ref = StepRef(WorkflowId("wf-sqlite-verbatim"), "charge")
                val unnormalized = """{"currency":"EUR",  "amount":42}"""
                journal.complete(ref, StepOutcome.Completed(unnormalized))
                journal.lookup(ref) shouldBe StepOutcome.Completed(unnormalized)
            }
        }
    }
}
