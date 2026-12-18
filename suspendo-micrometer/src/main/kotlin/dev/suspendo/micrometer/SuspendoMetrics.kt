package dev.suspendo.micrometer

import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.Tag
import io.micrometer.core.instrument.binder.MeterBinder
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration as KotlinDuration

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
     * Name of the unknown-outcome side-effect gauge: count of persisted
     * `INTENT_RECORDED` rows awaiting operator or reconciler resolution (D12).
     */
    public const val SIDE_EFFECTS_UNKNOWN_GAUGE: String = "suspendo.sideeffects.unknown"

    /**
     * Name of the queue-depth gauge: [QueueItemStatus.PENDING] items per durable
     * queue (issue #123) — the value `QueueJournal.queueDepth` returns.
     */
    public const val QUEUE_DEPTH_GAUGE: String = "suspendo.queue.depth"

    /**
     * Name of the dead-letter gauge: terminal [QueueItemStatus.DEAD] items per
     * durable queue (issue #123) — the dead-letter backlog an operator must
     * inspect or requeue.
     */
    public const val QUEUE_DEAD_GAUGE: String = "suspendo.queue.dead"

    /** Tag key carrying the queue name on [QUEUE_DEPTH_GAUGE] and [QUEUE_DEAD_GAUGE]. */
    public const val QUEUE_TAG: String = "queue"

    /**
     * Name of the prunable-run retention gauge (issue #120, D20): the value
     * `RetentionOps.countPrunable` returns for the configured retention — the
     * operational dry run behind the scheduled prune.
     */
    public const val RETENTION_PRUNABLE_GAUGE: String = "suspendo.retention.prunable"

    /**
     * Name of the pruned-rows retention counter (issue #120, D20): incremented
     * per completed prune batch from the honest `PruneResult`, one series per
     * journal table under the [TABLE_TAG] tag (see [SuspendoRetentionMetrics]).
     */
    public const val RETENTION_PRUNED_COUNTER: String = "suspendo.retention.pruned"

    /**
     * Tag key carrying the journal-table name on [RETENTION_PRUNED_COUNTER] —
     * values: `runs`, `steps`, `timers`, `signals`, `signal_waits`,
     * `side_effects`, `queue_items` (one per `PruneResult` count).
     */
    public const val TABLE_TAG: String = "table"

    /**
     * Name of the replay-time schema-mismatch counter (design notes D10 v2,
     * issue #269): incremented per detected mismatch through
     * [dev.suspendo.core.Suspendo.workflow]'s `onSchemaMismatch` hook — see
     * [SuspendoSchemaMismatchMetrics] for the binder and its policy filter.
     */
    public const val SCHEMA_MISMATCH_COUNTER: String = "suspendo.step.schema.mismatch"

    /**
     * Name of the step-duration histogram (design notes, M19; issue #288):
     * one [io.micrometer.core.instrument.Timer] record per **first-run** step
     * completion, fed through [dev.suspendo.core.Suspendo.workflow]'s
     * `onStepCompleted` hook — see [SuspendoStepDurationMetrics] for the
     * binder and its cardinality-honesty posture (a single untagged histogram
     * by default; step names are user-defined and never become tags).
     */
    public const val STEP_DURATION_TIMER: String = "suspendo.step.duration"

    /**
     * Binds the retention meters ([RETENTION_PRUNABLE_GAUGE] and the
     * table-tagged [RETENTION_PRUNED_COUNTER]) for a journal implementing
     * [RetentionOps] (issue #120, D20). The gauge counts with [retention] on
     * every scrape; the counter is incremented per prune batch by the host's
     * prune loop through [SuspendoRetentionMetrics.incrementPruned].
     *
     * @throws UnsupportedOperationException if [journal] does not implement
     * [RetentionOps].
     */
    @JvmOverloads
    // LongParameterList: the retention factory adds the configured cutoff to the
    // standard (journal, registry, tags) triple the other factories take (issue #120).
    @Suppress("LongParameterList")
    public fun retentionMetrics(
        journal: Journal,
        retention: java.time.Duration,
        registry: MeterRegistry,
        tags: Iterable<Tag> = emptyList(),
    ) {
        SuspendoRetentionMetrics(journal, retention, tags).bindTo(registry)
    }

    /**
     * [retentionMetrics] with [retention] in `kotlin.time.Duration` (design notes, D23):
     * converts and delegates to [SuspendoRetentionMetrics]; a non-finite [retention]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     *
     * @throws UnsupportedOperationException if [journal] does not implement [RetentionOps].
     */
    // LongParameterList: mirrors the java.time retentionMetrics factory above (issue #120).
    @Suppress("LongParameterList")
    public fun retentionMetrics(
        journal: Journal,
        retention: KotlinDuration,
        registry: MeterRegistry,
        tags: Iterable<Tag> = emptyList(),
    ) {
        SuspendoRetentionMetrics(journal, retention, tags).bindTo(registry)
    }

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
     * @throws UnsupportedOperationException if [journal] does not implement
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

    /**
     * Binds a gauge ([SIDE_EFFECTS_UNKNOWN_GAUGE]) reporting the count of
     * persisted side-effect rows currently in `INTENT_RECORDED` state (D12).
     *
     * @throws UnsupportedOperationException if [journal] does not implement
     * [SideEffectResolutionOps].
     */
    @JvmOverloads
    public fun unknownSideEffects(
        journal: Journal,
        registry: MeterRegistry,
        tags: Iterable<Tag> = emptyList(),
    ) {
        SuspendoSideEffectMetrics(journal, tags).bindTo(registry)
    }

    /**
     * Binds the per-queue gauges ([QUEUE_DEPTH_GAUGE] and [QUEUE_DEAD_GAUGE])
     * for [queues] (issue #123): one depth and one dead-letter gauge per
     * registered [QueueSpec], tagged by [QUEUE_TAG]. The tag domain is the
     * host-declared specs — never the journal's stored queue names — so meter
     * cardinality stays bounded by what the application registered.
     *
     * @throws UnsupportedOperationException if [journal] does not implement
     * [QueueJournal].
     */
    @JvmOverloads
    // LongParameterList: the queue factory adds the registered QueueSpec list to the
    // standard (journal, registry, tags) triple the other factories take (issue #123).
    @Suppress("LongParameterList")
    public fun queueGauges(
        journal: Journal,
        queues: List<QueueSpec<*>>,
        registry: MeterRegistry,
        tags: Iterable<Tag> = emptyList(),
    ) {
        SuspendoQueueMetrics(journal, queues, tags).bindTo(registry)
    }
}

/**
 * Standard Micrometer [MeterBinder] exposing [SuspendoMetrics.JOURNAL_STATUS_GAUGE]
 * (`suspendo.journal.steps`, base unit `steps`) per [StepStatus] under the
 * [SuspendoMetrics.STATUS_TAG] (`status`) tag, with optional extra [tags].
 *
 * @throws UnsupportedOperationException if [journal] does not implement [StepStatusCounts].
 */
public class SuspendoJournalMetrics @JvmOverloads constructor(
    journal: Journal,
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    private val counts: StepStatusCounts = journal as? StepStatusCounts
        ?: throw UnsupportedOperationException(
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

/**
 * Standard Micrometer [MeterBinder] exposing [SuspendoMetrics.SIDE_EFFECTS_UNKNOWN_GAUGE]
 * (`suspendo.sideeffects.unknown`, base unit `side_effects`) with optional extra [tags],
 * counting persisted side-effect rows currently in `INTENT_RECORDED` state (D12).
 *
 * @throws UnsupportedOperationException if [journal] does not implement [SideEffectResolutionOps].
 */
public class SuspendoSideEffectMetrics @JvmOverloads constructor(
    journal: Journal,
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    private val ops: SideEffectResolutionOps = journal as? SideEffectResolutionOps
        ?: throw UnsupportedOperationException(
            "journal ${journal::class.simpleName} does not implement " +
                "dev.suspendo.core.SideEffectResolutionOps — unknown side-effect gauge cannot be bound",
        )

    override fun bindTo(registry: MeterRegistry) {
        Gauge
            .builder(SuspendoMetrics.SIDE_EFFECTS_UNKNOWN_GAUGE, ops) { source ->
                runBlocking { source.countUnknownSideEffects() }.toDouble()
            }
            .description(DESCRIPTION)
            .baseUnit(BASE_UNIT)
            .tags(tags)
            .register(registry)
    }

    private companion object {
        private const val DESCRIPTION = "Number of side-effect rows in INTENT_RECORDED state with unknown outcome"
        private const val BASE_UNIT = "side_effects"
    }
}

/**
 * Standard Micrometer [MeterBinder] exposing the per-queue gauges (issue #123):
 * [SuspendoMetrics.QUEUE_DEPTH_GAUGE] (`suspendo.queue.depth`, [QueueItemStatus.PENDING]
 * items — the value `QueueJournal.queueDepth` returns) and
 * [SuspendoMetrics.QUEUE_DEAD_GAUGE] (`suspendo.queue.dead`, terminal
 * [QueueItemStatus.DEAD] items — the dead-letter backlog), both base unit `items`
 * and tagged by [SuspendoMetrics.QUEUE_TAG] (`queue`), with optional extra [tags].
 *
 * One pair of gauges is registered per entry of [queues] — the host-declared
 * [QueueSpec]s. The tag domain is deliberately the registered specs and never a
 * `SELECT DISTINCT queue_name` over the journal, which would grow meter
 * cardinality without bound. Queues without items report `0.0`, so every gauge
 * exists as soon as the binding is made.
 *
 * Like every Suspendo capability, a journal without [QueueJournal] fails fast
 * at construction instead of registering gauges that would silently report
 * zeros.
 *
 * @throws UnsupportedOperationException if [journal] does not implement [QueueJournal].
 */
public class SuspendoQueueMetrics @JvmOverloads constructor(
    journal: Journal,
    queues: List<QueueSpec<*>>,
    private val tags: Iterable<Tag> = emptyList(),
) : MeterBinder {

    private val queueJournal: QueueJournal = journal as? QueueJournal
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement " +
                "QueueJournal — queue gauges cannot be bound",
        )

    private val queueNames: List<String> = queues.map { it.name }

    override fun bindTo(registry: MeterRegistry) {
        queueNames.forEach { queueName ->
            bindQueueGauge(registry, queueName, QueueItemStatus.PENDING)
            bindQueueGauge(registry, queueName, QueueItemStatus.DEAD)
        }
    }

    private fun bindQueueGauge(registry: MeterRegistry, queueName: String, status: QueueItemStatus) {
        val gaugeName =
            if (status == QueueItemStatus.PENDING) SuspendoMetrics.QUEUE_DEPTH_GAUGE else SuspendoMetrics.QUEUE_DEAD_GAUGE
        val description =
            if (status == QueueItemStatus.PENDING) DEPTH_DESCRIPTION else DEAD_DESCRIPTION
        Gauge
            .builder(gaugeName, queueJournal) { source ->
                runBlocking { source.countQueueItems(queueName, status) }.toDouble()
            }
            .description(description)
            .baseUnit(BASE_UNIT)
            .tags(tags)
            .tag(SuspendoMetrics.QUEUE_TAG, queueName)
            .register(registry)
    }

    private companion object {
        private const val DEPTH_DESCRIPTION = "Number of PENDING queue items waiting in a Suspendo durable queue"
        private const val DEAD_DESCRIPTION = "Number of DEAD (dead-lettered) queue items in a Suspendo durable queue"
        private const val BASE_UNIT = "items"
    }
}
