package dev.suspendo.test

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Duration

/**
 * The testkit's in-memory journal against the canonical read-only run-query
 * capability contract (issue #277) — the same cases the SQL backends run.
 * Step rows record outcomes only in-memory (RUNNING is lease state, D5) and
 * carry no timestamps, so the contract's durable-step-row cases are not
 * registered.
 */
class InMemoryJournalRunQuerySpec : AbstractRunQueryContract<InMemoryJournal>(
    newJournal = { InMemoryJournal(VirtualClock()) },
    markTerminal = { journal, workflowId -> journal.markWorkflowCompleted(workflowId) },
    hasDurableStepRows = false,
) {
    init {
        test("a query never touches the header: a prunable run stays prunable across queries") {
            val clock = VirtualClock()
            val journal = InMemoryJournal(clock)
            val wf = WorkflowId("run-query-retention")
            journal.markWorkflowCompleted(wf)
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("42"))
            Suspendo.queryRun(journal, wf).shouldNotBeNull()

            // One hour passes on the journal's clock, then the dashboard polls again —
            // if the query touched the header, its retention age would reset (D24).
            clock.advanceBy(Duration.ofHours(1))
            val after = Suspendo.queryRun(journal, wf).shouldNotBeNull()

            after.header.shouldNotBeNull().updatedAt shouldBe clock.now().minus(Duration.ofHours(1))
            journal.countPrunable(Duration.ofMinutes(30)) shouldBe 1
        }
    }
}
