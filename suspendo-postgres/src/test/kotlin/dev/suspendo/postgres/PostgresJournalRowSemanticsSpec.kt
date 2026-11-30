package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * Postgres-specific row semantics beyond the backend-neutral protocol
 * contract (Testcontainers; requires a Docker daemon — see the module README):
 * attempt counting, the FAILED-record lifecycle (not terminal: re-runs return
 * to RUNNING and completions supersede failures), database-owned updated_at,
 * jsonb payload normalization, and the physical shape of a FAILED row.
 */
class PostgresJournalRowSemanticsSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        fun newRef(step: String): StepRef = StepRef(WorkflowId("wf-row-" + UUID.randomUUID()), step)

        test("replaying a step counts attempts; completion keeps the count") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.markRunning(ref) // crash + replay of a RUNNING step
            TestPostgres.storedRow(ref).attempt shouldBe 2
            journal.complete(ref, StepOutcome.Completed(CANONICAL_PAYLOAD))
            val row = TestPostgres.storedRow(ref)
            row.status shouldBe "COMPLETED"
            row.attempt shouldBe 2
        }

        test("markRunning returns a FAILED step to RUNNING — failed is not terminal") {
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = false))
            journal.markRunning(ref) // the re-execution attempt begins
            journal.lookup(ref).shouldBeNull()
            val row = TestPostgres.storedRow(ref)
            row.status shouldBe "RUNNING"
            row.attempt shouldBe 2 // the re-attempt is counted
            row.errorMessage.shouldBeNull()
            row.retryable.shouldBeNull()
        }

        test("a completion superseding a failure clears the failure detail") {
            val ref = newRef("charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = true))
            journal.complete(ref, StepOutcome.Completed(RETRY_PAYLOAD))
            val row = TestPostgres.storedRow(ref)
            row.status shouldBe "COMPLETED"
            row.payload shouldBe RETRY_PAYLOAD
            row.errorMessage.shouldBeNull()
            row.retryable.shouldBeNull()
        }

        test("updated_at is written by the database clock, never the app") {
            val ref = newRef("notify")
            journal.markRunning(ref)
            val ageSeconds = TestPostgres.secondsSinceLastUpdate(ref)
            (ageSeconds >= 0.0 && ageSeconds < 300.0) shouldBe true
        }

        test("a FAILED row clears the result payload and stores the failure detail") {
            val ref = newRef("notify")
            journal.fail(ref, StepOutcome.Failed("smtp down", retryable = true))
            val row = TestPostgres.storedRow(ref)
            row.status shouldBe "FAILED"
            row.payload.shouldBeNull()
            row.errorMessage shouldBe "smtp down"
            row.retryable shouldBe true
        }

        test("payload formatting is normalized by jsonb, content is preserved") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed("""{"amount":  42}"""))
            journal.lookup(ref) shouldBe StepOutcome.Completed("""{"amount": 42}""")
        }
    }
})

private const val CANONICAL_PAYLOAD = """{"amount": 42}"""
private const val RETRY_PAYLOAD = """{"attempt": 2}"""
