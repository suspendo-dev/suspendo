package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * The canonical contract for the optional [StepStatusCounts] capability
 * (issue #20): every journal that opts in must satisfy these cases. Storage
 * backends subclass it with their journal factory — the testkit
 * `InMemoryJournal`, `PostgresJournal` — so gauge semantics stay pinned
 * across implementations instead of drifting per backend.
 *
 * [T] is bounded by both [Journal] (the cases journal steps) and
 * [StepStatusCounts] (the cases read the counts), so the two surfaces are
 * exercised together without a cast.
 *
 * Unlike [AbstractJournalContract], every case asks the factory for a **fresh**
 * journal so counts are asserted against a known-empty store; a backend whose
 * storage is shared across instances (Postgres) resets it inside the factory.
 *
 * The factory may return `null` when the backend is unavailable in the current
 * environment (e.g. no Docker daemon for the Postgres specs) — no cases are
 * registered then, mirroring how suspendo-postgres gates its integration
 * specs on Testcontainers.
 */
public abstract class AbstractStepStatusCountsContract<T>(
    newJournal: () -> T?,
) : FunSpec({

    fun freshJournal(): T = requireNotNull(newJournal())

    if (newJournal() != null) {
        test("an empty journal reports no counts") {
            freshJournal().statusCounts() shouldBe emptyMap()
        }

        test("counts reflect one row per journaled step, by status") {
            val journal = freshJournal()
            journal.complete(StepRef(WorkflowId("wf-count-completed"), "charge"), StepOutcome.Completed("""{"n":1}"""))
            journal.fail(StepRef(WorkflowId("wf-count-failed"), "charge"), StepOutcome.Failed("smtp down", retryable = false))
            journal.statusCounts() shouldBe mapOf(
                StepStatus.COMPLETED to 1,
                StepStatus.FAILED to 1,
            )
        }

        test("a re-attempted step is counted once, at its current status") {
            val journal = freshJournal()
            val ref = StepRef(WorkflowId("wf-count-retry"), "charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = true, attempt = 1))
            journal.complete(ref, StepOutcome.Completed("""{"n":2}"""))
            journal.statusCounts() shouldBe mapOf(StepStatus.COMPLETED to 1)
        }
    }
}) where T : Journal, T : StepStatusCounts
