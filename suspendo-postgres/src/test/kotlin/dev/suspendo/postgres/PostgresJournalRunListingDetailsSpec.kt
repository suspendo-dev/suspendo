package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.util.UUID

/**
 * Postgres-specific run-listing details beyond the backend-neutral contract
 * (Testcontainers; requires a Docker daemon — see the module README):
 * last activity as database time, and expired leases no longer surfacing —
 * both judged by Postgres `now()`, never the application clock.
 */
class PostgresJournalRunListingDetailsSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        fun newRef(step: String): StepRef = StepRef(WorkflowId("wf-listing-" + UUID.randomUUID()), step)

        test("a listed run exposes its last activity") {
            val ref = newRef("charge")
            journal.complete(ref, StepOutcome.Completed(null))
            val run = journal.runs().single { it.workflowId == ref.workflowId }
            run.lastActivityAt.shouldNotBeNull()
            run.statusCounts shouldBe mapOf(StepStatus.COMPLETED to 1)
        }

        test("an expired lease no longer surfaces in the listing") {
            val ref = newRef("charge")
            journal.markRunning(ref)
            journal.runs().single { it.workflowId == ref.workflowId }.leasedBy.shouldNotBeNull()
            TestPostgres.shiftLease(ref, offsetSeconds = -1) // expired by database time
            val run = journal.runs().single { it.workflowId == ref.workflowId }
            run.leasedBy.shouldBeNull()
            run.leaseUntil.shouldBeNull()
        }
    }
})
