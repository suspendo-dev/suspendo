package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.simple.SimpleMeterRegistry

/**
 * The first Suspendo micrometer binding (issue #20) against a
 * [SimpleMeterRegistry]: gauge names, tags, and values after journaling steps.
 * Runs on the testkit `InMemoryJournal`, which opts in to the
 * `StepStatusCounts` capability — no sleeps, no real IO.
 */
class SuspendoMetricsSpec : FunSpec({

    test("every step status gets a gauge, reporting zero on an empty journal") {
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.journalStatusCounts(InMemoryJournal(), registry)
        StepStatus.entries.forEach { status ->
            registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
                .tag(SuspendoMetrics.STATUS_TAG, status.name)
                .gauge()
                .value() shouldBe 0.0
        }
    }

    test("gauges reflect the journaled step outcomes, refreshed on every scrape") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.journalStatusCounts(journal, registry)

        journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("""{"n":1}"""))
        journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("""{"n":2}"""))
        journal.fail(StepRef(WorkflowId("wf-3"), "notify"), StepOutcome.Failed("smtp down", retryable = true))

        fun gaugeValue(status: StepStatus): Double = registry
            .get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
            .tag(SuspendoMetrics.STATUS_TAG, status.name)
            .gauge()
            .value()

        gaugeValue(StepStatus.COMPLETED) shouldBe 2.0
        gaugeValue(StepStatus.FAILED) shouldBe 1.0
        // RUNNING is lease state: the in-memory journal never reports it
        gaugeValue(StepStatus.RUNNING) shouldBe 0.0

        // pull-based: a journaling change is visible on the next scrape
        journal.complete(StepRef(WorkflowId("wf-4"), "charge"), StepOutcome.Completed("""{"n":3}"""))
        gaugeValue(StepStatus.COMPLETED) shouldBe 3.0
    }

    test("a journal without the capability fails fast and registers nothing") {
        val registry = SimpleMeterRegistry()
        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null

            override suspend fun markRunning(ref: StepRef) { /* lease state: nothing durable */ }

            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) { /* not needed here */ }

            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) { /* not needed here */ }
        }

        val failure = shouldThrowExactly<IllegalArgumentException> {
            SuspendoMetrics.journalStatusCounts(bareJournal, registry)
        }
        failure.message shouldBe
            "journal ${bareJournal::class.simpleName} does not implement " +
            "dev.suspendo.core.StepStatusCounts — journal status gauges cannot be bound"
        registry.meters.shouldHaveSize(0)
    }
})
