package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant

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
 *
 * The issue-#287 filters ([RunListFilter]) are pinned here too. A backend
 * whose listing carries real timestamps passes `seedRunWithActivity` — a
 * seam that seeds one run whose last activity is exactly the given instant,
 * on the backend's own clock (a virtual clock for the embedded backend, a
 * storage-level stamp for the database clock) — and gains the deterministic
 * `since`-pagination cases; no case sleeps. A backend without timestamps
 * omits it and is pinned instead on the honest empty answer a cursor gets
 * when nothing can be dated past it.
 */
public abstract class AbstractRunListingContract<T>(
    newJournal: () -> T?,
    hasLeases: Boolean = false,
    seedRunWithActivity: (suspend (T, WorkflowId, Instant) -> Unit)? = null,
) : FunSpec({

    fun freshJournal(): T = requireNotNull(newJournal())

    val pageT1 = Instant.parse("2026-01-01T00:00:01Z")
    val pageT2 = Instant.parse("2026-01-01T00:00:02Z")
    val pageT3 = Instant.parse("2026-01-01T00:00:03Z")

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

        test("an empty filter and no filter answer the same unbounded listing (issue #287)") {
            val journal = freshJournal()
            journal.complete(StepRef(WorkflowId("wf-filter-a"), "charge"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-filter-b"), "charge"), StepOutcome.Completed(null))
            journal.runs(RunListFilter()) shouldBe journal.runs()
        }

        test("a limit bounds the listing to the first rows of the documented order (issue #287)") {
            val journal = freshJournal()
            journal.complete(StepRef(WorkflowId("wf-limit-a"), "charge"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-limit-b"), "charge"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-limit-c"), "charge"), StepOutcome.Completed(null))
            journal.runs(RunListFilter(limit = 2)).map { it.workflowId.value } shouldBe
                listOf("wf-limit-a", "wf-limit-b")
            journal.runs(RunListFilter(limit = 99)).map { it.workflowId.value } shouldBe
                listOf("wf-limit-a", "wf-limit-b", "wf-limit-c")
        }

        test("a non-positive limit fails fast naming the parameter (issue #287)") {
            shouldThrow<IllegalArgumentException> { RunListFilter(limit = 0) }
                .message.shouldContain("limit")
            shouldThrow<IllegalArgumentException> { RunListFilter(limit = -3) }
                .message.shouldContain("limit")
        }

        if (seedRunWithActivity != null) {
            val seed = seedRunWithActivity

            suspend fun seedThreeRuns(journal: T) {
                seed(journal, WorkflowId("wf-page-a"), pageT1)
                seed(journal, WorkflowId("wf-page-b"), pageT2)
                seed(journal, WorkflowId("wf-page-c"), pageT3)
            }

            test("a since cursor lists only runs strictly after it, in the same order (issue #287)") {
                val journal = freshJournal()
                seedThreeRuns(journal)
                journal.runs(RunListFilter(since = pageT2)).map { it.workflowId.value } shouldBe listOf("wf-page-c")
                journal.runs(RunListFilter(since = pageT1)).map { it.workflowId.value } shouldBe
                    listOf("wf-page-b", "wf-page-c")
                journal.runs(RunListFilter(since = pageT3)) shouldBe emptyList()
            }

            test("since and limit paginate the listing without gaps or repeats (issue #287)") {
                val journal = freshJournal()
                seedThreeRuns(journal)
                val full = journal.runs().map { it.workflowId.value }
                val page1 = journal.runs(RunListFilter(limit = 2))
                page1.map { it.workflowId.value } shouldBe listOf("wf-page-a", "wf-page-b")
                // keyset pagination: the next page's cursor is the previous page's own last activity
                val cursor1 = page1.last().lastActivityAt.shouldNotBeNull()
                cursor1 shouldBe pageT2
                val page2 = journal.runs(RunListFilter(since = cursor1, limit = 2))
                page2.map { it.workflowId.value } shouldBe listOf("wf-page-c")
                val cursor2 = page2.last().lastActivityAt.shouldNotBeNull()
                cursor2 shouldBe pageT3
                journal.runs(RunListFilter(since = cursor2, limit = 2)) shouldBe emptyList()
                (page1 + page2).map { it.workflowId.value } shouldBe full
            }
        } else {
            test("a since cursor on a backend without timestamps lists nothing it cannot date (issue #287)") {
                val journal = freshJournal()
                journal.complete(StepRef(WorkflowId("wf-since"), "charge"), StepOutcome.Completed(null))
                journal.runs(RunListFilter(since = Instant.EPOCH)) shouldBe emptyList()
                journal.runs().shouldHaveSize(1) // the unfiltered listing is unchanged
            }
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
