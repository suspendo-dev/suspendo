package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.binder.MeterBinder
import kotlinx.coroutines.runBlocking

/**
 * Micrometer bindings for Suspendo (issue #20) — the entry point for wiring
 * Suspendo's journals into a host application's metrics facade.
 *
 * Bindings are pull-based: a gauge is registered per [StepStatus] and reads
 * the counts from the journal on every scrape. The journal must opt in to the
 * optional [StepStatusCounts] capability (`PostgresJournal` and the
 * suspendo-test `InMemoryJournal` do); a journal without the capability makes
 * binding fail fast instead of registering gauges that would silently report
 * zeros.
 */
public object SuspendoMetrics {

    /**
     * Name of the journal-status gauges: one gauge per [StepStatus],
     * distinguished by the [STATUS_TAG] tag.
     */
    public const val JOURNAL_STATUS_GAUGE: String = "suspendo.journal.steps"

    /** Tag key carrying the [StepStatus] name on [JOURNAL_STATUS_GAUGE]. */
    public const val STATUS_TAG: String = "status"

    /**
     * Binds gauges for the journal's stored step rows, by status
     * (`RUNNING` / `COMPLETED` / `FAILED`) — the operational view of how much
     * durable work the journal holds (issue #20). Statuses without rows
     * report `0.0`, so every gauge exists as soon as the binding is made.
     *
     * The gauges poll [StepStatusCounts.statusCounts] on the registry's
     * scraping thread, bridging the suspend journal API with [runBlocking] —
     * the polling thread is a metrics scanner, where a short blocking await
     * (the Postgres read runs on `Dispatchers.IO` inside) is expected.
     *
     * @throws IllegalArgumentException if [journal] does not implement
     * [StepStatusCounts].
     */
    @JvmOverloads
    public fun journalStatusCounts(
        journal: Journal,
        registry: MeterRegistry,
        tags: Iterable<Tag> = emptyList(),
    ) {
        SuspendoJournalMetrics(journal, tags).bindTo(registry)
    }
}

/**
 * Standard Micrometer [MeterBinder] exposing [SuspendoMetrics.JOURNAL_STATUS_GAUGE]
 * (`suspendo.journal.steps`, base unit `steps`) per [StepStatus] under the
 * [SuspendoMetrics.STATUS_TAG] (`status`) tag, with optional extra [tags].
 *
 * @throws IllegalArgumentException if [journal] does not implement [StepStatusCounts].
 */
public class SuspendoJournalMetrics @JvmOverloads constructor(
    journal: Journal,
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    private val counts: StepStatusCounts = journal as? StepStatusCounts
        ?: throw IllegalArgumentException(
            "journal ${journal::class.simpleName} does not implement " +
                "dev.suspendo.core.StepStatusCounts — journal status gauges cannot be bound",
        )

    override fun bindTo(registry: MeterRegistry) {
        StepStatus.entries.forEach { status ->
            Gauge
                .builder(SuspendoMetrics.JOURNAL_STATUS_GAUGE, counts) { source ->
                    runBlocking { source.statusCounts()[status] ?: 0 }.toDouble()
                }
                .description(DESCRIPTION)
                .baseUnit(BASE_UNIT)
                .tags(tags)
                .tag(SuspendoMetrics.STATUS_TAG, status.name)
                .register(registry)
        }
    }

    private companion object {
        private const val DESCRIPTION = "Number of step rows stored in the Suspendo journal, grouped by status"
        private const val BASE_UNIT = "steps"
    }
}
