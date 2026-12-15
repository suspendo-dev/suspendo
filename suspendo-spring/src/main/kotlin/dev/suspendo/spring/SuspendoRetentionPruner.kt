package dev.suspendo.spring

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.Journal
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.Suspendo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.apache.commons.logging.LogFactory
import java.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration
import kotlin.time.toKotlinDuration

/**
 * Safety cap on how many bounded prune batches one tick of the scheduled prune
 * loop may run back to back (issue #120): with the default
 * [DEFAULT_PRUNE_BATCH_SIZE] one tick deletes at most 10 000 runs, so a giant
 * backlog can never hold the loop coroutine forever — the remainder waits for
 * the next tick (the backlog drains at `batchSize ×
 * [RETENTION_MAX_BATCHES_PER_TICK]` per [SuspendoRetentionPruner.pruneInterval]).
 */
internal const val RETENTION_MAX_BATCHES_PER_TICK: Int = 100

/**
 * Spring-hosted scheduled journal retention pruner (design notes D20, issue
 * #120): repeats bounded [Suspendo.prune] calls while a batch pruned exactly
 * [batchSize] runs, capped per tick — the same loop semantics as the Ktor
 * `retention { ... }` block. Hosted in [SuspendoPollers] / [SuspendoLifecycle]
 * exactly like the pollers: started with the context, cancelled before the
 * worker drain. A failing prune is logged and ends the tick — it never kills
 * the loop and is retried on the next tick. Disabled by default — the library
 * never deletes journal history unless the operator asks (D20); in Spring Boot
 * the loop is enabled with `suspendo.retention.enabled=true`.
 *
 * **Run start is serialized with prune (issue #140, the D20 guarded replay
 * start):** a *terminal* workflow id re-invoked directly (the queue requeue
 * path, or user code re-running a failed id) touches its run header before
 * every journaled access until it writes its first step — a replay whose
 * journal a prune just truncated aborts with `WorkflowHistoryPrunedException`
 * instead of resurrecting a live header over emptied history, and a run
 * re-invoked *after* a prune committed is a clean first run. Every touch
 * freshens the header's `updated_at`, so a run kept alive by wake-up loops
 * stays unprunable for as long as it keeps being re-invoked (D20's stated
 * consequence).
 */
// LongParameterList: the constructor is the config surface and mirrors the Ktor
// `retention { ... }` block field for field (retention, batchSize, pruneInterval,
// listeners beside the journal) — splitting it would hide a required knob (D20).
@Suppress("LongParameterList")
public class SuspendoRetentionPruner(
    /**
     * The journal the loop prunes; must implement [RetentionOps] (checked in
     * the `init` fail-fast). Exposed for diagnostics.
     */
    public val journal: Journal,
    /**
     * Retention cutoff for terminal-run history — a run is prunable when its
     * header has been terminal (`COMPLETED` / `FAILED`) for longer than this
     * duration, judged by the backend clock (D20). Required — there is **no
     * default retention** by design (keep-everything holds until asked, D20).
     * Must be positive.
     */
    public val retention: Duration,
    /**
     * Upper bound on runs deleted per one [Suspendo.prune] call. Defaults to
     * [DEFAULT_PRUNE_BATCH_SIZE] (100); must be positive. The loop repeats
     * bounded prune calls within a tick until a batch comes back below this
     * size (the backlog drained) or [RETENTION_MAX_BATCHES_PER_TICK] batches ran.
     */
    public val batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
    /**
     * How often the scheduled loop scans for prunable runs. Defaults to five
     * minutes — retention pruning is background garbage collection, and the
     * interval only bounds how long a run lingers past its cutoff (a failing
     * prune is retried on the next tick). Must be positive.
     */
    public val pruneInterval: Duration = Duration.ofMinutes(5),
    /**
     * Observers of every completed prune batch, invoked in order after each
     * successful [Suspendo.prune] (the Micrometer `suspendo.retention.pruned`
     * counter wires in here, issue #120). A failing listener is logged and
     * isolated — it never stops pruning or the other listeners.
     */
    public val listeners: List<SuspendoPruneListener> = emptyList(),
) {

    init {
        require(retention > Duration.ZERO) { "Suspendo retention `retention` must be positive, got $retention" }
        require(batchSize > 0) { "Suspendo retention `batchSize` must be positive, got $batchSize" }
        require(pruneInterval > Duration.ZERO) {
            "Suspendo retention `pruneInterval` must be positive, got $pruneInterval"
        }
        check(journal is RetentionOps) {
            "Suspendo retention requires a journal implementing dev.suspendo.core.RetentionOps " +
                "(${journal::class.qualifiedName} does not) — use a capable backend or remove the retention configuration"
        }
    }

    /**
     * [SuspendoRetentionPruner] with [retention] and [pruneInterval] in `kotlin.time.Duration`
     * (design notes, D23): converts and delegates to the primary constructor; a non-finite
     * duration ([KotlinDuration.INFINITE] or its negation) fails fast with
     * [IllegalArgumentException].
     */
    // LongParameterList: mirrors the primary constructor's D20 config surface.
    @Suppress("LongParameterList")
    public constructor(
        journal: Journal,
        retention: KotlinDuration,
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
        pruneInterval: KotlinDuration = 5.minutes,
        listeners: List<SuspendoPruneListener> = emptyList(),
    ) : this(
        journal = journal,
        retention = retention.toFiniteJavaDuration("retention"),
        batchSize = batchSize,
        pruneInterval = pruneInterval.toFiniteJavaDuration("pruneInterval"),
        listeners = listeners,
    )

    /**
     * Starts the prune loop on [scope]; called by [SuspendoLifecycle.start] like
     * the pollers' own `start` methods. The returned [Job] is cancelled by
     * [SuspendoLifecycle.stop] before the worker drain.
     */
    public fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            drainPrunableBatches()
            delay(pruneInterval.toKotlinDuration())
        }
    }

    // One tick of the prune loop: repeats bounded Suspendo.prune calls while a
    // batch pruned exactly batchSize runs (the backlog drains in bounded
    // batches), stopping at RETENTION_MAX_BATCHES_PER_TICK so one tick cannot
    // loop forever on a giant backlog. A failing prune is logged and ends the
    // tick — it never kills the loop and is retried on the next tick.
    private suspend fun drainPrunableBatches() {
        repeat(RETENTION_MAX_BATCHES_PER_TICK) {
            val result = runCatching { Suspendo.prune(journal, retention, batchSize) }
                .getOrElse { cause ->
                    if (cause is CancellationException) throw cause
                    log.error("Suspendo retention prune failed — retrying on the next tick", cause)
                    return
                }
            listeners.forEach { listener ->
                runCatching { listener.onPruneResult(result) }.getOrElse { cause ->
                    if (cause is CancellationException) throw cause
                    log.error("Suspendo retention prune listener failed", cause)
                }
            }
            if (result.prunedRuns < batchSize) return
        }
    }

    private companion object {
        private val log = LogFactory.getLog(SuspendoRetentionPruner::class.java)
    }
}

private fun KotlinDuration.toFiniteJavaDuration(name: String): Duration {
    require(isFinite()) { "$name must be finite, got $this" }
    return toJavaDuration()
}
