package dev.suspendo.postgres

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * The payload round-trip contract against a real Postgres (Testcontainers;
 * requires a Docker daemon — see the module README): the journal completes any
 * `String?` a step returns (D13 amendment, issue #173). A payload Postgres
 * accepts as `jsonb` stays stored unwrapped (asserted with raw SQL); anything
 * Postgres rejects is wrapped losslessly and unwrapped on every read.
 */
class PostgresJournalPayloadSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        fun newRef(step: String): StepRef = StepRef(WorkflowId("wf-payload-" + UUID.randomUUID()), step)

        test("a plain string completes and reads back literally") {
            val ref = newRef("notify")
            journal.complete(ref, StepOutcome.Completed(PLAIN_PAYLOAD))
            journal.lookup(ref) shouldBe StepOutcome.Completed(PLAIN_PAYLOAD)
        }

        test("a string containing U+0000 and the literal escape text round-trip literally") {
            val nulRef = newRef("split")
            journal.complete(nulRef, StepOutcome.Completed(NUL_PAYLOAD))
            journal.lookup(nulRef) shouldBe StepOutcome.Completed(NUL_PAYLOAD)
            val escapeRef = newRef("escape")
            journal.complete(escapeRef, StepOutcome.Completed(ESCAPE_TEXT_PAYLOAD))
            journal.lookup(escapeRef) shouldBe StepOutcome.Completed(ESCAPE_TEXT_PAYLOAD)
        }

        test("an empty string completes and reads back literally") {
            val ref = newRef("noop")
            journal.complete(ref, StepOutcome.Completed(""))
            journal.lookup(ref) shouldBe StepOutcome.Completed("")
        }

        test("a JSON document is stored unwrapped — the column holds the JSON text, not the wrapper") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(JSON_PAYLOAD))
            TestPostgres.withConnection { connection ->
                connection.prepareStatement(
                    "SELECT payload FROM $TABLE_NAME WHERE workflow_id = ? AND step_name = ?",
                ).use { statement ->
                    statement.setString(1, ref.workflowId.value)
                    statement.setString(2, ref.name)
                    statement.executeQuery().use { rows ->
                        check(rows.next()) { "no journal row for $ref" }
                        val stored = rows.getString("payload")
                        stored shouldBe JSON_PAYLOAD
                        (stored.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe false
                    }
                }
            }
        }

        test("engine end to end: a step returning a plain string completes once and a replay skips the body") {
            val id = WorkflowId("wf-payload-e2e-" + UUID.randomUUID())
            var executions = 0
            Suspendo.workflow(id, journal) { step("notify") { executions++; PLAIN_PAYLOAD } }
            Suspendo.workflow(id, journal) { step("notify") { executions++; PLAIN_PAYLOAD } }
            executions shouldBe 1
            journal.lookup(StepRef(id, "notify")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe PLAIN_PAYLOAD
        }
    }
})

private const val PLAIN_PAYLOAD = "sent"
private const val NUL_PAYLOAD = "before\u0000after"
private const val ESCAPE_TEXT_PAYLOAD = "\\u0000"
private const val JSON_PAYLOAD = """{"amount": 42}"""
