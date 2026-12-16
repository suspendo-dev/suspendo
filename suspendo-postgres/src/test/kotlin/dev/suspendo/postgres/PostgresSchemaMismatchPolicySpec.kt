package dev.suspendo.postgres

import dev.suspendo.core.SchemaMismatchEvent
import dev.suspendo.core.SchemaMismatchPolicy
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepSchemaMismatchException
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * The D10 v2 replay compatibility check end-to-end on real Postgres
 * (Testcontainers; requires a Docker daemon — see the module README): a
 * v1-shaped journaled payload replayed by bumped code, both policy paths.
 * The comparison itself is engine-side, above the journals, so the
 * exhaustive policy matrix is pinned by the suspendo-core specs; this one
 * proves the check rides the real `jsonb` journal unchanged.
 */
class PostgresSchemaMismatchPolicySpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        test("a v1 journaled payload replayed by bumped code warns-and-continues, or fails fast") {
            val wf = WorkflowId("wf-pg-mm-${UUID.randomUUID()}")
            // the pre-bump (v1) incarnation's row: the old-shape payload under a hash
            // the bumped code can never compute again — the engine compares before decode
            journal.complete(StepRef(wf, "receipt"), StepOutcome.Completed("""{"id":"v1","total":1}""", "v1-recorded-hash"))

            val events = mutableListOf<SchemaMismatchEvent>()
            val result = Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
                onSchemaMismatch = { events.add(it) },
            ) {
                step("receipt") { "v2" } // the bumped code — never runs on this replay
            }
            // the journaled v1 payload returned — jsonb-normalized on the real round trip — block skipped
            result shouldBe """{"id": "v1", "total": 1}"""
            events.shouldHaveSize(1)
            events[0].workflowId shouldBe wf
            events[0].stepName shouldBe "receipt"
            events[0].recordedHash shouldBe "v1-recorded-hash"
            events[0].policy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE

            // FAIL_FAST: the same drift aborts with the typed exception before decode
            val thrown = shouldThrow<StepSchemaMismatchException> {
                Suspendo.workflow(wf, journal, schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST) {
                    step("receipt") { "v2" }
                }
            }
            thrown.workflowId shouldBe wf
            thrown.stepName shouldBe "receipt"
            thrown.recordedHash shouldBe "v1-recorded-hash"
        }
    }
})
