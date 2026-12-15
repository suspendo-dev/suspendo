package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.binder.MeterBinder
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration as KotlinDuration

/** A journal with no optional capabilities — the fail-fast case for the retention binder. */
private class RetentionBareJournal : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null

    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit

    // No run headers exist in this fake: the guarded replay start's touch answers
    // "no header" — the safe first-run verdict (design notes, D20; issue #140).
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}

private val RETENTION: Duration = Duration.ofHours(1)

private fun prunedCounter(registry: SimpleMeterRegistry, table: String) =
    registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER).tag(SuspendoMetrics.TABLE_TAG, table).counter()

/**
 * The retention meters (issue #120, D20) against a [SimpleMeterRegistry] and the
 * testkit [InMemoryJournal]: the `suspendo.retention.prunable` gauge reflects known
 * prunable counts on scrape (pull-based), the `suspendo.retention.pruned` counter
 * increments per table from a real `PruneResult` (and from a fully populated one for
 * the tags a steps-only journal cannot produce), the fail-fast on a journal without
 * `RetentionOps`, and the too-early `incrementPruned` guard.
 */
class SuspendoRetentionMetricsSpec : FunSpec({

    /** Two terminal runs aged past [RETENTION]: `wf-1` with two completed steps, `wf-2` with one. */
    fun seedPrunableRuns(journal: InMemoryJournal, clock: VirtualClock) {
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            journal.complete(StepRef(WorkflowId("wf-1"), "notify"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("2"))
            journal.markWorkflowCompleted(WorkflowId("wf-1"))
            journal.markWorkflowCompleted(WorkflowId("wf-2"))
            clock.advanceBy(Duration.ofHours(2)) // both headers are now 2h old
        }
    }

    test("gauge reports the prunable count with the configured retention on scrape") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        val registry = SimpleMeterRegistry()
        val binder: MeterBinder = SuspendoRetentionMetrics(journal, RETENTION)
        binder.bindTo(registry)
        binder.bindTo(registry) // idempotent

        val gauge = registry.get(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE).gauge()
        gauge.value() shouldBe 0.0 // nothing terminal yet
        gauge.id.baseUnit shouldBe "runs"
        gauge.id.description shouldBe "Number of terminal Suspendo runs currently prunable (retention dry run, D20)"

        seedPrunableRuns(journal, clock) // completes 2 runs, then advances the clock 2h
        gauge.value() shouldBe 2.0 // pull-based: the next scrape sees the aged runs

        // a run terminal *after* the advance is younger than the cutoff: still not prunable
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-fresh"), "charge"), StepOutcome.Completed("3"))
            journal.markWorkflowCompleted(WorkflowId("wf-fresh"))
        }
        gauge.value() shouldBe 2.0
    }

    test("counter increments per table from a real PruneResult; every series exists at bind time") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        val registry = SimpleMeterRegistry()
        val binder = SuspendoRetentionMetrics(journal, RETENTION)
        binder.bindTo(registry)

        // all eight table series exist at zero before the first prune
        registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER).counters().shouldHaveSize(8)
        listOf("runs", "steps", "timers", "signals", "signal_waits", "side_effects", "queue_items", "events")
            .forEach { table -> prunedCounter(registry, table).count() shouldBe 0.0 }

        seedPrunableRuns(journal, clock)
        // two outbound event rows on wf-1 (D21): the prune deletes them with the
        // run, so the events series increments by a known non-zero count
        runBlocking {
            journal.publishEventRecord(WorkflowId("wf-1"), "charged", """{"amount":42}""")
            journal.publishEventRecord(WorkflowId("wf-1"), "notified", null)
        }
        val result = runBlocking { journal.prune(RETENTION, 100) }
        result.prunedRuns shouldBe 2
        result.eventsDeleted shouldBe 2
        binder.incrementPruned(result) // what the prune loop reports through SuspendoPruneListener

        prunedCounter(registry, "runs").count() shouldBe 2.0
        prunedCounter(registry, "steps").count() shouldBe 3.0
        prunedCounter(registry, "timers").count() shouldBe 0.0
        prunedCounter(registry, "signals").count() shouldBe 0.0
        prunedCounter(registry, "signal_waits").count() shouldBe 0.0
        prunedCounter(registry, "side_effects").count() shouldBe 0.0
        prunedCounter(registry, "queue_items").count() shouldBe 0.0
        prunedCounter(registry, "events").count() shouldBe 2.0
    }

    test("counter maps every PruneResult count to its table tag and accumulates") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        val binder = SuspendoRetentionMetrics(
            journal,
            RETENTION,
            listOf(Tag.of("journal", "orders")), // extra tags ride along on every series
        )
        binder.bindTo(registry)
        val fullyPopulated = PruneResult(
            prunedRuns = 1,
            stepsDeleted = 2,
            timersDeleted = 3,
            signalsDeleted = 4,
            signalWaitsDeleted = 5,
            sideEffectsDeleted = 6,
            queueItemsDeleted = 7,
            eventsDeleted = 8,
        )

        binder.incrementPruned(fullyPopulated)
        binder.incrementPruned(fullyPopulated)

        fun counter(table: String) = registry.get(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
            .tag("journal", "orders").tag(SuspendoMetrics.TABLE_TAG, table).counter()
        counter("runs").count() shouldBe 2.0
        counter("steps").count() shouldBe 4.0
        counter("timers").count() shouldBe 6.0
        counter("signals").count() shouldBe 8.0
        counter("signal_waits").count() shouldBe 10.0
        counter("side_effects").count() shouldBe 12.0
        counter("queue_items").count() shouldBe 14.0
        counter("events").count() shouldBe 16.0
    }

    test("a journal without RetentionOps fails fast and registers nothing") {
        val registry = SimpleMeterRegistry()
        val bareJournal = RetentionBareJournal()

        val failure = shouldThrowExactly<UnsupportedOperationException> {
            SuspendoMetrics.retentionMetrics(bareJournal, RETENTION, registry)
        }
        failure.message shouldBe
            "this journal backend (${bareJournal::class.qualifiedName}) does not implement " +
            "RetentionOps — retention metrics cannot be bound"
        registry.meters.shouldHaveSize(0)
    }

    test("incrementPruned refuses to run before bindTo instead of dropping counts") {
        val binder = SuspendoRetentionMetrics(InMemoryJournal(), RETENTION)
        val failure = shouldThrowExactly<IllegalStateException> {
            binder.incrementPruned(PruneResult(1, 0, 0, 0, 0, 0, 0, 0))
        }
        failure.message shouldContain "requires bindTo(registry)"
    }

    test("kotlin.time.Duration constructor and retentionMetrics overload delegate and reject non-finite values") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock) // 2 runs aged 2h

        val registry = SimpleMeterRegistry()
        SuspendoRetentionMetrics(journal, 1.hours).bindTo(registry)
        registry.get(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE).gauge().value() shouldBe 2.0

        val taggedRegistry = SimpleMeterRegistry()
        SuspendoMetrics.retentionMetrics(journal, 3.hours, taggedRegistry, listOf(Tag.of("env", "test")))
        taggedRegistry.get(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE).tag("env", "test").gauge().value() shouldBe 0.0

        val defaultTagsRegistry = SimpleMeterRegistry()
        SuspendoMetrics.retentionMetrics(journal, 1.hours, defaultTagsRegistry)
        defaultTagsRegistry.get(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE).gauge().value() shouldBe 2.0

        shouldThrowExactly<UnsupportedOperationException> {
            SuspendoMetrics.retentionMetrics(RetentionBareJournal(), 1.hours, SimpleMeterRegistry())
        }
        for (inf in listOf(KotlinDuration.INFINITE, -KotlinDuration.INFINITE)) {
            val emptyRegistry = SimpleMeterRegistry()
            shouldThrowExactly<IllegalArgumentException> {
                SuspendoRetentionMetrics(journal, inf)
            }.message shouldBe "retention must be finite, got $inf"
            shouldThrowExactly<IllegalArgumentException> {
                SuspendoMetrics.retentionMetrics(journal, inf, emptyRegistry)
            }.message shouldBe "retention must be finite, got $inf"
            emptyRegistry.meters.shouldHaveSize(0)
        }
    }
})
