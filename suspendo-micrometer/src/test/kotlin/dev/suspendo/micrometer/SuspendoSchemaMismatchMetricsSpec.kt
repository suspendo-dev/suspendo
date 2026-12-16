package dev.suspendo.micrometer

import dev.suspendo.core.SchemaMismatchEvent
import dev.suspendo.core.SchemaMismatchPolicy
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepSchemaMismatchException
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking

/** The counter's current value — every assertion reads the single bound series. */
private fun mismatchCounter(registry: SimpleMeterRegistry): Counter =
    registry.get(SuspendoMetrics.SCHEMA_MISMATCH_COUNTER).counter()

/**
 * Seeds a completed `receipt` step row under a foreign hash — replaying the
 * raw step then computes the current-code hash, which cannot match, so the
 * lookup detects a mismatch (the same seeding the engine specs use).
 */
private fun seedForeignHashStep(journal: InMemoryJournal, wf: WorkflowId, stepName: String) {
    runBlocking { journal.complete(StepRef(wf, stepName), StepOutcome.Completed("old-shape", "deadbeef")) }
}

/**
 * The `suspendo.step.schema.mismatch` counter (design notes D10 v2; issue
 * #269): incremented per mismatch event the `onSchemaMismatch` hook delivers,
 * under [SchemaMismatchPolicy.WARN_AND_CONTINUE] only — driven end to end
 * through the same seam the engine specs use (a real `Suspendo.workflow`
 * replay over the testkit `InMemoryJournal`, raw steps; the module has no
 * serialization codegen, and the check is engine-side above the journals, so
 * one backend suffices).
 */
class SuspendoSchemaMismatchMetricsSpec : FunSpec({

    test("bindTo registers the counter at zero, before any mismatch exists") {
        val registry = SimpleMeterRegistry()
        SuspendoSchemaMismatchMetrics().bindTo(registry)
        mismatchCounter(registry).count() shouldBe 0.0
    }

    test("a WARN_AND_CONTINUE mismatch increments the counter once") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-counter-warn")
        seedForeignHashStep(journal, wf, "receipt")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoSchemaMismatchMetrics()
        metrics.bindTo(registry)
        runBlocking {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
                onSchemaMismatch = metrics::onSchemaMismatch,
            ) {
                step("receipt") { "new-shape" }
            }
        }
        mismatchCounter(registry).count() shouldBe 1.0
    }

    test("two mismatched steps in one replay increment twice") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-counter-two-steps")
        seedForeignHashStep(journal, wf, "receipt")
        seedForeignHashStep(journal, wf, "summary")

        val registry = SimpleMeterRegistry()
        val metrics = SuspendoSchemaMismatchMetrics()
        metrics.bindTo(registry)
        runBlocking {
            Suspendo.workflow(wf, journal, onSchemaMismatch = metrics::onSchemaMismatch) {
                step("receipt") { "new-receipt" }
                step("summary") { "new-summary" }
            }
        }
        mismatchCounter(registry).count() shouldBe 2.0
    }

    test("matching hashes decode normally and never increment") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-counter-match")
        // a real v1 run records the raw hash the current code computes
        runBlocking {
            Suspendo.workflow(wf, journal) {
                step("receipt") { "old-shape" }
            }
        }
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoSchemaMismatchMetrics()
        metrics.bindTo(registry)
        runBlocking {
            Suspendo.workflow(wf, journal, onSchemaMismatch = metrics::onSchemaMismatch) {
                step("receipt") { "new-shape" }
            }
        }
        mismatchCounter(registry).count() shouldBe 0.0
    }

    test("IGNORE mismatches never increment — the operator asked for silence") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-counter-ignore")
        seedForeignHashStep(journal, wf, "receipt")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoSchemaMismatchMetrics()
        metrics.bindTo(registry)
        val result = runBlocking {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.IGNORE,
                onSchemaMismatch = metrics::onSchemaMismatch,
            ) {
                step("receipt") { "new-shape" }
            }
        }
        result shouldBe "old-shape" // the run continues, only the count stays at zero
        mismatchCounter(registry).count() shouldBe 0.0
    }

    test("FAIL_FAST mismatches never increment — the typed exception is the signal") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-counter-fail")
        seedForeignHashStep(journal, wf, "receipt")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoSchemaMismatchMetrics()
        metrics.bindTo(registry)
        val events = mutableListOf<SchemaMismatchEvent>()
        shouldThrow<StepSchemaMismatchException> {
            runBlocking {
                Suspendo.workflow(
                    wf, journal,
                    schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST,
                    // the hook still fires under FAIL_FAST; the binder filters it out
                    onSchemaMismatch = { events.add(it); metrics.onSchemaMismatch(it) },
                ) {
                    step("receipt") { "new-shape" }
                }
            }
        }
        events.shouldHaveSize(1)
        mismatchCounter(registry).count() shouldBe 0.0
    }

    test("extra tags attach to the counter") {
        val registry = SimpleMeterRegistry()
        SuspendoSchemaMismatchMetrics(Tags.of("env", "prod")).bindTo(registry)
        registry.get(SuspendoMetrics.SCHEMA_MISMATCH_COUNTER).tag("env", "prod").counter().count() shouldBe 0.0
    }

    test("onSchemaMismatch before bindTo fails fast instead of dropping the count") {
        val metrics = SuspendoSchemaMismatchMetrics()
        val event = SchemaMismatchEvent(
            WorkflowId("wf-mm-counter-unbound"), "receipt", "recorded", "current",
            SchemaMismatchPolicy.WARN_AND_CONTINUE,
        )
        shouldThrowExactly<IllegalStateException> { metrics.onSchemaMismatch(event) }
    }
})
