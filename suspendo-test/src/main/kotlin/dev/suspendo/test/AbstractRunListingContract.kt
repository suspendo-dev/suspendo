package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe

/**
 * The canonical contract for the optional [RunListing] capability (issue
 * #26): every journal that opts in must satisfy these cases. Storage backends
 * subclass it with their journal factory — the testkit `InMemoryJournal`,
 * `PostgresJournal` — so the listing semantics admin tooling renders stay
 * pinned across implementations instead of drifting per backend.
 *
 * [T] is bounded by both [Journal] (the cases journal steps) and
 * [RunListing] (the cases read the listing). Like
 * [AbstractStepStatusCountsContract], every case asks the factory for a
 * **fresh** journal so listings are asserted against a known-empty store and
 * reads go through the same instance the writes used; a backend whose storage
 * is shared across instances (Postgres) resets it inside the factory. The
 * factory may return `null` when the backend is unavailable in the current
 * environment (e.g. no Docker daemon for the Postgres specs) — no cases are
 * registered then.
 *
 * Timestamps and leases are backend-defined: the shared cases pin only what
 * every opt-in backend guarantees, plus no lease fabricated for a fully
 * terminal run. A backend that owns leases passes `hasLeases = true` to also
 * pin that an in-flight (leased) step surfaces the lease pair.
 */
public abstract class AbstractRunListingContract<T>(
    newJournal: () -> T?,
    hasLeases: Boolean = false,
) : FunSpec({

    fun freshJournal(): T = requireNotNull(newJournal())

    if (newJournal() != null) {
        test("an empty journal lists no runs") {
            freshJournal().runs() shouldBe emptyList()
        }

        test("one run with mixed step statuses lists once, with per-status counts") {
            val journal = freshJournal()
            val workflow = WorkflowId("wf-listing-mixed")
            journal.complete(StepRef(workflow, "charge"), StepOutcome.Completed("""{"n":1}"""))
            journal.fail(StepRef(workflow, "notify"), StepOutcome.Failed("smtp down", retryable = false))
            val runs = journal.runs()
            runs.map { it.workflowId } shouldBe listOf(workflow)
            runs.single().statusCounts shouldBe mapOf(
                StepStatus.COMPLETED to 1,
                StepStatus.FAILED to 1,
            )
        }

        test("multiple runs are listed in deterministic workflow-id order") {
            val journal = freshJournal()
            val late = WorkflowId("wf-listing-late")
            val early = WorkflowId("wf-listing-early")
            journal.complete(StepRef(late, "charge"), StepOutcome.Completed(null))
            journal.complete(StepRef(early, "charge"), StepOutcome.Completed(null))
            journal.runs().map { it.workflowId } shouldBe listOf(early, late)
        }

        test("a run whose steps are all terminal exposes no lease") {
            val journal = freshJournal()
            val workflow = WorkflowId("wf-listing-terminal")
            journal.complete(StepRef(workflow, "charge"), StepOutcome.Completed(null))
            val run = journal.runs().single()
            run.leasedBy.shouldBeNull()
            run.leaseUntil.shouldBeNull()
        }

        if (hasLeases) {
            test("a run with an in-flight step exposes its lease") {
                val journal = freshJournal()
                val workflow = WorkflowId("wf-listing-lease")
                journal.markRunning(StepRef(workflow, "charge"))
                val run = journal.runs().single()
                run.leasedBy.shouldNotBeNull()
                run.leaseUntil.shouldNotBeNull()
            }
        }
    }
}) where T : Journal, T : RunListing
