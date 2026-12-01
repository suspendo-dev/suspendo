package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.micrometer.SuspendoJournalMetrics
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag

/** Opt-in Micrometer binding config (`metrics { ... }` on [SuspendoConfig]); disabled by default. */
public class MetricsConfig {

    /** Target [MeterRegistry] for `suspendo.journal.steps` gauges. Required when enabled. */
    public var registry: MeterRegistry? = null

    /** Optional extra Micrometer [Tag]s attached to every bound gauge. */
    public var tags: Iterable<Tag> = emptyList()
}

internal fun installMetrics(journal: Journal, metrics: MetricsConfig) {
    val registry = checkNotNull(metrics.registry) {
        "Suspendo metrics require a `registry` — set `registry = ...` inside metrics { ... } or remove the metrics block"
    }
    SuspendoJournalMetrics(journal, metrics.tags).bindTo(registry)
}
