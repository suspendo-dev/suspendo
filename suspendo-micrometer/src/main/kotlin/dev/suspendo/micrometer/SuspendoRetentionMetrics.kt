package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.RetentionOps
import io.micrometer.core.instrument.Counter
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.binder.MeterBinder
import kotlinx.coroutines.runBlocking
import java.time.Duration
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration

/**
 * Standard Micrometer [MeterBinder] for journal retention (design notes D20,
 * issue #120), pairing the operational dry run with the honest prune outcome:
 *
 * - Gauge [SuspendoMetrics.RETENTION_PRUNABLE_GAUGE] (`suspendo.retention.prunable`,
 *   base unit `runs`): the value `RetentionOps.countPrunable` returns for the
 *   [retention] configured here, read from the journal on every scrape (pull-based,
 *   like every Suspendo gauge).
 * - Counter [SuspendoMetrics.RETENTION_PRUNED_COUNTER] (`suspendo.retention.pruned`):
 *   incremented per completed prune batch via [incrementPruned] from the returned
 *   [PruneResult], tagged by [SuspendoMetrics.TABLE_TAG] (`table`) with exactly these
 *   tag values — `runs` ([PruneResult.prunedRuns]), `steps` ([PruneResult.stepsDeleted]),
 *   `timers` ([PruneResult.timersDeleted]), `signals` ([PruneResult.signalsDeleted]),
 *   `signal_waits` ([PruneResult.signalWaitsDeleted]),
 *   `side_effects` ([PruneResult.sideEffectsDeleted]),
 *   `queue_items` ([PruneResult.queueItemsDeleted]),
 *   `events` ([PruneResult.eventsDeleted]). All eight series are created at
 *   bind time (at zero), so the tag domain is fully visible before the first prune.
 *
 * Counts are honest by construction (D20): [PruneResult] reports rows actually
 * deleted, so the counter sums what pruning touched, not candidates selected.
 *
 * Like every Suspendo capability, a journal without [RetentionOps] fails fast at
 * construction with [UnsupportedOperationException] instead of registering meters
 * that would silently report zeros.
 *
 * @throws UnsupportedOperationException if [journal] does not implement [RetentionOps].
 */
public class SuspendoRetentionMetrics @JvmOverloads constructor(
    journal: Journal,
    /** The retention cutoff the [SuspendoMetrics.RETENTION_PRUNABLE_GAUGE] counts with; judged by the backend clock (D20). */
    private val retention: Duration,
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    private val ops: RetentionOps = journal as? RetentionOps
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement " +
                "RetentionOps — retention metrics cannot be bound",
        )

    /**
     * [SuspendoRetentionMetrics] with [retention] in `kotlin.time.Duration` (design notes, D23):
     * converts and delegates to the primary constructor; a non-finite [retention]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     *
     * @throws UnsupportedOperationException if [journal] does not implement [RetentionOps].
     */
    public constructor(
        journal: Journal,
        retention: KotlinDuration,
        tags: Iterable<Tag> = emptyList(),
    ) : this(
        journal = journal,
        retention = retention.toFiniteJavaDuration("retention"),
        tags = tags,
    )

    /** Set by [bindTo]; [incrementPruned] refuses to run before binding (no silently dropped counts). */
    @Volatile
    private var boundRegistry: MeterRegistry? = null

    override fun bindTo(registry: MeterRegistry) {
        boundRegistry = registry
        Gauge
            .builder(SuspendoMetrics.RETENTION_PRUNABLE_GAUGE, ops) { source ->
                runBlocking { source.countPrunable(retention) }.toDouble()
            }
            .description(PRUNABLE_DESCRIPTION)
            .baseUnit(BASE_UNIT)
            .tags(tags)
            .register(registry)
        tableCounts.forEach { (table, _) -> prunedCounter(registry, table) }
    }

    /**
     * Increments the [SuspendoMetrics.RETENTION_PRUNED_COUNTER] series per table from one
     * bounded prune's [PruneResult] — the hook a host's prune loop calls (the Spring
     * pruner wires it through a `SuspendoPruneListener` bean, issue #120).
     *
     * @throws IllegalStateException if called before [bindTo] — counters exist only
     * after binding, and dropping prune counts silently is never acceptable.
     */
    public fun incrementPruned(result: PruneResult) {
        val registry = checkNotNull(boundRegistry) {
            "SuspendoRetentionMetrics.incrementPruned requires bindTo(registry) — " +
                "bind the binder before reporting prunes so no prune count is dropped"
        }
        tableCounts.forEach { (table, count) ->
            prunedCounter(registry, table).increment(count(result).toDouble())
        }
    }

    /** One counter per [SuspendoMetrics.TABLE_TAG] value; looked up-or-created by Micrometer. */
    private fun prunedCounter(registry: MeterRegistry, table: String): Counter = Counter
        .builder(SuspendoMetrics.RETENTION_PRUNED_COUNTER)
        .description(PRUNED_DESCRIPTION)
        .tags(Tags.concat(tags, SuspendoMetrics.TABLE_TAG, table))
        .register(registry)

    private companion object {
        private const val PRUNABLE_DESCRIPTION =
            "Number of terminal Suspendo runs currently prunable (retention dry run, D20)"
        private const val PRUNED_DESCRIPTION = "Suspendo journal rows deleted by retention pruning, per table"
        private const val BASE_UNIT = "runs"

        /**
         * The [SuspendoMetrics.TABLE_TAG] domain: one entry per [PruneResult] count, in
         * D20's table order — `events` joined the prune last (D21), after queue items.
         */
        private val tableCounts: List<Pair<String, (PruneResult) -> Int>> = listOf(
            "runs" to { it.prunedRuns },
            "steps" to { it.stepsDeleted },
            "timers" to { it.timersDeleted },
            "signals" to { it.signalsDeleted },
            "signal_waits" to { it.signalWaitsDeleted },
            "side_effects" to { it.sideEffectsDeleted },
            "queue_items" to { it.queueItemsDeleted },
            "events" to { it.eventsDeleted },
        )
    }
}

private fun KotlinDuration.toFiniteJavaDuration(name: String): Duration {
    require(isFinite()) { "$name must be finite, got $this" }
    return toJavaDuration()
}
