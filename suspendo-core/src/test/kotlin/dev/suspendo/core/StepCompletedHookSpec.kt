package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration.Companion.milliseconds

/**
 * A [Clock] that advances by a fixed tick on **every read** — the deterministic
 * duration seam for the `onStepCompleted` hook (issue #288): the engine reads
 * the clock exactly twice around a first-run completion (start and journaled
 * end), so the reported duration is exactly one tick, with no wall time and no
 * sleeps involved. Test-double journals carry their own clocks and never read
 * this one, so no other engine read can shift the measurement.
 */
private class TickingClock(startAt: Instant = Instant.ofEpochSecond(0), private val tick: Duration) : Clock {
    private val current = AtomicReference(startAt)
    override fun now(): Instant = current.getAndUpdate { it.plus(tick) }
}

@Serializable
private data class HookReceipt(val id: String)

/**
 * The `onStepCompleted` hook (design notes, M19; issue #288): fires once per
 * **first-run** step completion, after the `Completed` outcome is journaled,
 * carrying the workflow id, step name, clock-measured duration, and completing
 * attempt. Replays short-circuit on the completed record before the execution
 * loop and must never re-fire; failures journal `Failed` and throw without
 * firing. Cross-backend coverage is not required here (the hook is engine-side,
 * above the journals); one real-Postgres end-to-end lives in suspendo-postgres
 * where the slice's contract suites run.
 */
class StepCompletedHookSpec : FunSpec({

    test("each first-run completion fires once with the id, name, duration, and attempt 1") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hook-first-run")
        val events = mutableListOf<StepCompletedEvent>()
        Suspendo.workflow(
            wf, journal,
            clock = TickingClock(tick = Duration.ofMillis(25)),
            onStepCompleted = { events.add(it) },
        ) {
            step("charge") { "ok" }
            step<HookReceipt>("typed") { HookReceipt("b") } // the typed overload shares the same path
        }
        events.shouldContainExactly(
            StepCompletedEvent(
                workflowId = wf,
                stepName = "charge",
                duration = Duration.ofMillis(25), // the deterministic start/end tick pair
                attempt = 1,
            ),
            StepCompletedEvent(wf, "typed", Duration.ofMillis(25), 1), // every step fires; raw and typed alike
        )
    }

    test("a replay never re-fires — the completed record short-circuits before the loop") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hook-replay")
        val events = mutableListOf<StepCompletedEvent>()
        val executions = AtomicInteger(0)
        val hook: (StepCompletedEvent) -> Unit = { events.add(it) }
        Suspendo.workflow(wf, journal, onStepCompleted = hook) {
            step("charge") { executions.incrementAndGet(); "ok" }
        }
        Suspendo.workflow(wf, journal, onStepCompleted = hook) {
            step("charge") { executions.incrementAndGet(); "replayed-body-must-not-run" }
        }
        executions.get() shouldBe 1 // the replay returned the recorded payload without running the block
        events.shouldHaveSize(1)
        events[0].workflowId shouldBe wf
        events[0].stepName shouldBe "charge"
        events[0].attempt shouldBe 1
    }

    test("a failed step never fires — retryable failures and exhaustion stay silent") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hook-failure")
        val events = mutableListOf<StepCompletedEvent>()
        val boom = IllegalStateException("gateway down")
        shouldThrow<StepRetriesExhaustedException> {
            Suspendo.workflow(
                wf, journal,
                delay = { /* virtual: no real sleep */ },
                onStepCompleted = { events.add(it) },
            ) {
                step("charge", retry = RetryPolicy.fixed(delay = 1.milliseconds, maxAttempts = 3)) {
                    throw boom
                }
            }
        }
        events.shouldHaveSize(0)
    }

    test("a step that completes on a retry carries the attempt and the accumulated backoff") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-hook-retry")
        val clock = VirtualClock()
        val events = mutableListOf<StepCompletedEvent>()
        val attempts = AtomicInteger(0)
        val firstTryBoom = IllegalStateException("first try fails, retryable")
        Suspendo.workflow(
            wf, journal,
            clock = clock,
            // the virtual-time seam (D8): retry backoff moves the clock instead of sleeping
            delay = { clock.advanceBy(it) },
            onStepCompleted = { events.add(it) },
        ) {
            step(
                "charge",
                retry = RetryPolicy.fixed(delay = 100.milliseconds, maxAttempts = 2),
            ) {
                if (attempts.incrementAndGet() == 1) throw firstTryBoom
                "ok"
            }
        }
        attempts.get() shouldBe 2
        events.shouldContainExactly(
            StepCompletedEvent(
                workflowId = wf,
                stepName = "charge",
                duration = Duration.ofMillis(100), // start read at t=0, completion read after the one backoff
                attempt = 2,
            ),
        )
    }
})
