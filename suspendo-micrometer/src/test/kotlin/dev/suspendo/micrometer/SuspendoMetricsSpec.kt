package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.binder.MeterBinder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry

private class FixedCountsJournal(private val counts: Map<StepStatus, Int>) : Journal, StepStatusCounts {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null

    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit

    override suspend fun statusCounts(): Map<StepStatus, Int> = counts
}

/**
 * The first Suspendo micrometer binding (issue #20) against a
 * [SimpleMeterRegistry]: gauge names, tags, and values after journaling steps.
 * Runs on the testkit `InMemoryJournal`, which opts in to the
 * `StepStatusCounts` capability — no sleeps, no real IO.
 */
class SuspendoMetricsSpec : FunSpec({

    test("every step status gets a gauge, reporting zero on an empty journal") {
        val registry = SimpleMeterRegistry()
        // Micrometer gauges reference their source weakly, so a journal the test
        // stops touching after binding can be collected mid-assertion and the
        // gauge answers NaN instead of 0.0 — the module run grew (issue #288)
        // and the extra GC pressure found exactly that. Scrape the journal the
        // way the gauge itself does: the local stays strongly reachable for the
        // weak ref through every assertion.
        val journal = InMemoryJournal()
        SuspendoMetrics.journalStatusCounts(journal, registry)
        StepStatus.entries.forEach { status ->
            kotlinx.coroutines.runBlocking { journal.statusCounts() }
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

            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }

        val failure = shouldThrowExactly<UnsupportedOperationException> {
            SuspendoMetrics.journalStatusCounts(bareJournal, registry)
        }
        failure.message shouldBe
            "journal ${bareJournal::class.simpleName} does not implement " +
            "dev.suspendo.core.StepStatusCounts — journal status gauges cannot be bound"
        registry.meters.shouldHaveSize(0)
    }

    test("SuspendoJournalMetrics implements MeterBinder, sets metadata, and reports RUNNING/COMPLETED/FAILED") {
        val journal = FixedCountsJournal(mapOf(StepStatus.RUNNING to 2, StepStatus.COMPLETED to 5, StepStatus.FAILED to 1))
        val binder: MeterBinder = SuspendoJournalMetrics(journal)
        val registry = SimpleMeterRegistry()
        binder.bindTo(registry)
        binder.bindTo(registry) // idempotent

        registry.meters.shouldHaveSize(StepStatus.entries.size)
        fun gauge(s: StepStatus) = registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE).tag(SuspendoMetrics.STATUS_TAG, s.name).gauge()
        gauge(StepStatus.RUNNING).apply {
            value() shouldBe 2.0
            id.baseUnit shouldBe "steps"
            id.description shouldBe "Number of step rows stored in the Suspendo journal, grouped by status"
        }
        gauge(StepStatus.COMPLETED).value() shouldBe 5.0
        gauge(StepStatus.FAILED).value() shouldBe 1.0
    }

    test("extra tags isolate multiple journals on one registry and never override the status tag") {
        val orders = InMemoryJournal()
        val billing = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.journalStatusCounts(orders, registry, Tags.of("journal", "orders", "status", "ignored"))
        SuspendoJournalMetrics(billing, Tags.of("journal", "billing")).bindTo(registry)
        orders.complete(StepRef(WorkflowId("o-1"), "charge"), StepOutcome.Completed("1"))
        billing.fail(StepRef(WorkflowId("b-1"), "invoice"), StepOutcome.Failed("err", retryable = false))

        registry.meters.shouldHaveSize(StepStatus.entries.size * 2)
        registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
            .tag("journal", "orders").tag(SuspendoMetrics.STATUS_TAG, StepStatus.COMPLETED.name).gauge().value() shouldBe 1.0
        registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
            .tag("journal", "billing").tag(SuspendoMetrics.STATUS_TAG, StepStatus.FAILED.name).gauge().value() shouldBe 1.0
    }

    test("unknownSideEffects gauge reflects INTENT_RECORDED count across record and resolution transitions") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        val binder: MeterBinder = SuspendoSideEffectMetrics(journal)
        binder.bindTo(registry)
        binder.bindTo(registry) // idempotent

        val gauge = registry.get(SuspendoMetrics.SIDE_EFFECTS_UNKNOWN_GAUGE).gauge()
        gauge.id.baseUnit shouldBe "side_effects"
        gauge.id.description shouldBe "Number of side-effect rows in INTENT_RECORDED state with unknown outcome"
        gauge.value() shouldBe 0.0

        val chargeRef = StepRef(WorkflowId("wf-1"), "charge")
        val emailRef = StepRef(WorkflowId("wf-2"), "email")
        val shipRef = StepRef(WorkflowId("wf-3"), "ship")
        journal.recordIntent(chargeRef, "k1")
        journal.recordIntent(emailRef, "k2")
        journal.recordIntent(shipRef, "k3")
        gauge.value() shouldBe 3.0

        journal.resolveCompleted(chargeRef, """{"ok":true}""")
        gauge.value() shouldBe 2.0

        journal.resolveFailed(emailRef, "bounced")
        gauge.value() shouldBe 1.0

        journal.allowRetry(shipRef)
        gauge.value() shouldBe 0.0
    }

    test("unknownSideEffects supports extra tags and fails fast on a journal lacking SideEffectResolutionOps") {
        val orders = InMemoryJournal()
        val billing = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        SuspendoMetrics.unknownSideEffects(orders, registry, Tags.of("journal", "orders"))
        SuspendoMetrics.unknownSideEffects(billing, registry, Tags.of("journal", "billing"))
        orders.recordIntent(StepRef(WorkflowId("o-1"), "charge"), "ko-1")

        registry.get(SuspendoMetrics.SIDE_EFFECTS_UNKNOWN_GAUGE).tag("journal", "orders").gauge().value() shouldBe 1.0
        registry.get(SuspendoMetrics.SIDE_EFFECTS_UNKNOWN_GAUGE).tag("journal", "billing").gauge().value() shouldBe 0.0

        val bareRegistry = SimpleMeterRegistry()
        val bareJournal = FixedCountsJournal(emptyMap())
        val failure = shouldThrowExactly<UnsupportedOperationException> {
            SuspendoMetrics.unknownSideEffects(bareJournal, bareRegistry)
        }
        failure.message shouldBe
            "journal ${bareJournal::class.simpleName} does not implement " +
            "dev.suspendo.core.SideEffectResolutionOps — unknown side-effect gauge cannot be bound"
        bareRegistry.meters.shouldHaveSize(0)
    }
})
