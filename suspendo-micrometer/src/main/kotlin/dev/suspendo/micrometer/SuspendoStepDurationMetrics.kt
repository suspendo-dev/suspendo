package dev.suspendo.micrometer

import dev.suspendo.core.StepCompletedEvent
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Timer
import io.micrometer.core.instrument.binder.MeterBinder

/**
 * Standard Micrometer [MeterBinder] for the first duration histogram
 * (design notes, M19; issue #288): [SuspendoMetrics.STEP_DURATION_TIMER]
 * (`suspendo.step.duration`) — one [Timer] record per **first-run** step
 * completion, carrying the execution time the engine measured on its injected
 * clock (every retry backoff wait included; replays are never recorded — a
 * completed record short-circuits the step before the execution loop, and a
 * failed step never fires the hook).
 *
 * # Cardinality honesty
 *
 * The timer is a **single untagged histogram** (plus the binder's static
 * [tags], if given): step names are user-defined, so a `step` tag would grow
 * meter cardinality without bound — the same posture that keeps the queue
 * gauges' tag domain on the registered specs. Callers who want per-step
 * series own that decision: the binder's [onStepCompleted] handler is an
 * ordinary function over the [StepCompletedEvent] (which carries the step
 * name), so a host can wrap it and record onto its own tagged timers —
 *
 * ```
 * val stepMetrics = SuspendoStepDurationMetrics()
 * stepMetrics.bindTo(registry)
 * Suspendo.workflow(id, journal, onStepCompleted = stepMetrics::onStepCompleted) { ... }
 * ```
 *
 * The engine carries no metrics dependency; the timer binds to
 * [dev.suspendo.core.Suspendo.workflow]'s `onStepCompleted` hook — the same
 * host-fed posture as [SuspendoSchemaMismatchMetrics.onSchemaMismatch] and
 * [SuspendoRetentionMetrics.incrementPruned].
 *
 * Like the other event-fed binder there is no journal capability to probe —
 * the timer is event-fed — so the fail-fast here guards the wiring order:
 * recording before [bindTo] throws [IllegalStateException] instead of dropping
 * samples silently (the [SuspendoSchemaMismatchMetrics] rule).
 */
public class SuspendoStepDurationMetrics @JvmOverloads constructor(
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    /** Set by [bindTo]; [onStepCompleted] refuses to run before binding (no silently dropped samples). */
    @Volatile
    private var boundRegistry: MeterRegistry? = null

    override fun bindTo(registry: MeterRegistry) {
        boundRegistry = registry
        stepDurationTimer(registry) // created at zero, so the series exists before the first completion
    }

    /**
     * The `onStepCompleted` handler a host passes to
     * [dev.suspendo.core.Suspendo.workflow]: records the event's duration onto
     * the single histogram. A host wanting its own tagger wraps this call (the
     * [StepCompletedEvent] carries the step name) and records onto its own
     * tagged timers — the default keeps cardinality honest.
     *
     * @throws IllegalStateException if called before [bindTo] — the timer
     * exists only after binding, and dropping duration samples silently is
     * never acceptable.
     */
    public fun onStepCompleted(event: StepCompletedEvent) {
        val registry = checkNotNull(boundRegistry) {
            "SuspendoStepDurationMetrics.onStepCompleted requires bindTo(registry) — " +
                "bind the binder before subscribing to Suspendo.workflow's onStepCompleted hook " +
                "so no duration sample is dropped"
        }
        stepDurationTimer(registry).record(event.duration)
    }

    /** The single timer series, looked up-or-created by Micrometer (idempotent rebinds). */
    private fun stepDurationTimer(registry: MeterRegistry): Timer = Timer
        .builder(SuspendoMetrics.STEP_DURATION_TIMER)
        .description(DESCRIPTION)
        .tags(tags)
        .register(registry)

    private companion object {
        private const val DESCRIPTION =
            "Duration of first-run Suspendo step executions (replays and failures never record)"
    }
}
