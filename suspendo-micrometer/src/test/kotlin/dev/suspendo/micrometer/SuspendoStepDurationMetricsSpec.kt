package dev.suspendo.micrometer

import dev.suspendo.core.Clock
import dev.suspendo.core.StepCompletedEvent
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** The timer's current sample — every assertion reads the single bound series. */
private fun stepDurationTimer(registry: SimpleMeterRegistry): Timer =
    registry.get(SuspendoMetrics.STEP_DURATION_TIMER).timer()

/**
 * A [Clock] advancing by a fixed tick on every read — the deterministic
 * duration seam (the engine reads it exactly twice around a first-run
 * completion), so the timer's recorded total time is asserted exactly.
 */
private class TickingClock(startAt: Instant = Instant.ofEpochSecond(0), private val tick: Duration) : Clock {
    private val current = AtomicReference(startAt)
    override fun now(): Instant = current.getAndUpdate { it.plus(tick) }
}

/**
 * The `suspendo.step.duration` histogram (design notes, M19; issue #288): one
 * Timer record per **first-run** step completion — driven end to end through
 * the same seam the engine specs use (a real `Suspendo.workflow` run/replay
 * over the testkit `InMemoryJournal`, raw steps). A single untagged histogram
 * by default: step names are user-defined and never become tags (cardinality
 * honesty); a host wanting per-step series wraps the handler itself.
 */
class SuspendoStepDurationMetricsSpec : FunSpec({

    test("bindTo registers the timer at zero, before any completion exists") {
        val registry = SimpleMeterRegistry()
        SuspendoStepDurationMetrics().bindTo(registry)
        stepDurationTimer(registry).count() shouldBe 0.0
        stepDurationTimer(registry).totalTime(TimeUnit.MILLISECONDS) shouldBe 0.0
    }

    test("a first-run completion records one sample with the engine-measured duration") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-timer-first-run")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoStepDurationMetrics()
        metrics.bindTo(registry)
        runBlocking {
            Suspendo.workflow(
                wf, journal,
                clock = TickingClock(tick = Duration.ofMillis(25)),
                onStepCompleted = metrics::onStepCompleted,
            ) {
                step("charge") { "ok" }
            }
        }
        stepDurationTimer(registry).count() shouldBe 1.0
        stepDurationTimer(registry).totalTime(TimeUnit.MILLISECONDS) shouldBe 25.0
    }

    test("a replay adds nothing — the completed record short-circuits before the loop") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-timer-replay")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoStepDurationMetrics()
        metrics.bindTo(registry)
        runBlocking {
            val hook = metrics::onStepCompleted
            Suspendo.workflow(wf, journal, onStepCompleted = hook) {
                step("charge") { "ok" }
            }
            Suspendo.workflow(wf, journal, onStepCompleted = hook) {
                step("charge") { "replayed-body-must-not-run" }
            }
        }
        stepDurationTimer(registry).count() shouldBe 1.0
    }

    test("a failed step never records — no sample without a journaled completion") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-timer-failure")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoStepDurationMetrics()
        metrics.bindTo(registry)
        shouldThrow<IllegalStateException> {
            runBlocking {
                Suspendo.workflow(wf, journal, onStepCompleted = metrics::onStepCompleted) {
                    step("charge") { throw IllegalStateException("gateway down") }
                }
            }
        }
        stepDurationTimer(registry).count() shouldBe 0.0
    }

    test("cardinality honesty: the default timer is untagged; extra tags stay static, never per-step") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-timer-untagged")
        val registry = SimpleMeterRegistry()
        val metrics = SuspendoStepDurationMetrics()
        metrics.bindTo(registry)
        runBlocking {
            Suspendo.workflow(wf, journal, onStepCompleted = metrics::onStepCompleted) {
                step("charge") { "ok" } // user-defined step names never become meter tags
            }
        }
        stepDurationTimer(registry).id.tags shouldBe emptyList()

        val tagged = SimpleMeterRegistry()
        SuspendoStepDurationMetrics(Tags.of("env", "prod")).bindTo(tagged)
        tagged.get(SuspendoMetrics.STEP_DURATION_TIMER).tag("env", "prod").timer().count() shouldBe 0.0
    }

    test("onStepCompleted before bindTo fails fast instead of dropping the sample") {
        val metrics = SuspendoStepDurationMetrics()
        val event = StepCompletedEvent(WorkflowId("wf-mm-timer-unbound"), "charge", Duration.ofMillis(1), 1)
        shouldThrowExactly<IllegalStateException> { metrics.onStepCompleted(event) }
    }
})
