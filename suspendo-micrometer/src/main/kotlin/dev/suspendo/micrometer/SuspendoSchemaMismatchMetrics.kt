package dev.suspendo.micrometer

import dev.suspendo.core.SchemaMismatchEvent
import dev.suspendo.core.SchemaMismatchPolicy
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.binder.MeterBinder

/**
 * Standard Micrometer [MeterBinder] for the replay-time schema-mismatch
 * counter (design notes D10 v2, issue #269):
 * [SuspendoMetrics.SCHEMA_MISMATCH_COUNTER] (`suspendo.step.schema.mismatch`)
 * — one increment per replayed step whose journaled schema hash differs from
 * the hash the current code computes.
 *
 * The engine carries no metrics dependency; the counter binds to
 * [dev.suspendo.core.Suspendo.workflow]'s `onSchemaMismatch` hook — bind the
 * binder, then pass its handler at the host's workflow call sites (the same
 * host-fed posture as [SuspendoRetentionMetrics.incrementPruned]):
 *
 * ```
 * val mismatchMetrics = SuspendoSchemaMismatchMetrics(Tags.of("env", "prod"))
 * mismatchMetrics.bindTo(registry)
 * Suspendo.workflow(id, journal, onSchemaMismatch = mismatchMetrics::onSchemaMismatch) { ... }
 * ```
 *
 * Only [SchemaMismatchPolicy.WARN_AND_CONTINUE] events increment: under
 * `FAIL_FAST` the typed `StepSchemaMismatchException` is the loud signal, and
 * `IGNORE` is the operator's requested silence. The hook fires under every
 * policy and the [SchemaMismatchEvent] carries the observed `policy`, so a
 * host wanting a count there can wire its own filter.
 *
 * Unlike the journal-backed binders there is no journal capability to probe —
 * the counter is event-fed — so the fail-fast here guards the wiring order:
 * incrementing before [bindTo] throws [IllegalStateException] instead of
 * dropping counts silently (the [SuspendoRetentionMetrics.incrementPruned]
 * rule).
 */
public class SuspendoSchemaMismatchMetrics @JvmOverloads constructor(
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    /** Set by [bindTo]; [onSchemaMismatch] refuses to run before binding (no silently dropped counts). */
    @Volatile
    private var boundRegistry: MeterRegistry? = null

    override fun bindTo(registry: MeterRegistry) {
        boundRegistry = registry
        mismatchCounter(registry) // created at zero, so the series exists before the first mismatch
    }

    /**
     * The `onSchemaMismatch` handler a host passes to
     * [dev.suspendo.core.Suspendo.workflow]: increments the counter once per
     * `WARN_AND_CONTINUE` mismatch event, ignores the other policies.
     *
     * @throws IllegalStateException if called before [bindTo] — the counter
     * exists only after binding, and dropping mismatch counts silently is
     * never acceptable.
     */
    public fun onSchemaMismatch(event: SchemaMismatchEvent) {
        val registry = checkNotNull(boundRegistry) {
            "SuspendoSchemaMismatchMetrics.onSchemaMismatch requires bindTo(registry) — " +
                "bind the binder before subscribing to Suspendo.workflow's onSchemaMismatch hook " +
                "so no mismatch count is dropped"
        }
        if (event.policy != SchemaMismatchPolicy.WARN_AND_CONTINUE) return
        mismatchCounter(registry).increment()
    }

    /** The single counter series, looked up-or-created by Micrometer (idempotent rebinds). */
    private fun mismatchCounter(registry: MeterRegistry): Counter = Counter
        .builder(SuspendoMetrics.SCHEMA_MISMATCH_COUNTER)
        .description(DESCRIPTION)
        .tags(tags)
        .register(registry)

    private companion object {
        private const val DESCRIPTION =
            "Number of replayed Suspendo step schema mismatches detected under WARN_AND_CONTINUE (D10 v2)"
    }
}
