package dev.suspendo.ktor

import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.Journal
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.Suspendo
import io.ktor.server.application.Application
import io.ktor.server.application.log
import io.ktor.util.AttributeKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toJavaDuration

/**
 * Attribute key exposing the [Job] of the plugin-hosted retention prune loop
 * when `retention { ... }` is enabled:
 * `application.attributes[SuspendoRetentionPrunerJobKey]`. Absent when the
 * block is not enabled; present (and active) from `ApplicationStarted`,
 * cancelled at `ApplicationStopping` — before the worker drain.
 */
public val SuspendoRetentionPrunerJobKey: AttributeKey<Job> = AttributeKey("SuspendoRetentionPrunerJob")

/**
 * Safety cap on how many bounded prune batches one tick of the scheduled
 * prune loop may run back to back (issue #120): with the default
 * [DEFAULT_PRUNE_BATCH_SIZE] one tick deletes at most 10 000 runs, so a giant
 * backlog can never hold the loop coroutine forever — the remainder waits for
 * the next tick (the backlog drains at `batchSize ×
 * [RETENTION_MAX_BATCHES_PER_TICK]` per [RetentionConfig.pruneInterval]).
 */
internal const val RETENTION_MAX_BATCHES_PER_TICK: Int = 100

/**
 * Opt-in journal retention configuration (`retention { ... }` on
 * [SuspendoConfig], design notes D20, issue #120); disabled by default — the
 * library never deletes journal history unless the operator asks (D20).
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
public class RetentionConfig {

    /**
     * Retention cutoff for terminal-run history — a run is prunable when its
     * header has been terminal (`COMPLETED` / `FAILED`) for longer than this
     * duration, judged by the backend clock (D20). Required — there is **no
     * default retention** by design (keep-everything holds until asked, D20):
     * enabling the block without a positive duration fails fast at startup.
     * Accepts any positive [Duration]; the backend converts to its own clock
     * arithmetic.
     */
    public var retention: Duration? = null

    /**
     * Upper bound on runs deleted per one `RetentionOps.prune` call. Defaults
     * to [DEFAULT_PRUNE_BATCH_SIZE] (100); must be positive. The scheduled
     * loop repeats bounded prune calls within a tick until a batch comes back
     * below this size (the backlog drained) or
     * [RETENTION_MAX_BATCHES_PER_TICK] batches ran.
     */
    public var batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE

    /**
     * How often the scheduled loop scans for prunable runs. Defaults to
     * 5 minutes — retention pruning is background garbage collection, and the
     * interval only bounds how long a run lingers past its cutoff, so most
     * deployments never need to tune it (a failing prune is retried on the
     * next tick). Must be positive.
     */
    public var pruneInterval: Duration = 5.minutes
}

/**
 * Wires the drain-aware scheduled prune loop (issue #120, D20) for a non-null
 * `retention { ... }` configuration — called from the [Suspendo] plugin body
 * inside the poller wiring block, so the loop's `ApplicationStopping` handler
 * subscribes before the worker drain handler: the documented safe shutdown
 * order (loop cancelled first, workers drain second, scope released with the
 * application).
 *
 * Fails fast at install time on a missing or non-positive
 * [RetentionConfig.retention] (D20 fixes no default retention), a
 * non-positive [RetentionConfig.batchSize] or [RetentionConfig.pruneInterval],
 * and a journal that does not implement [RetentionOps].
 */
internal fun installRetentionPruner(application: Application, journal: Journal, retention: RetentionConfig) {
    val cutoff = checkNotNull(retention.retention) {
        "Suspendo retention requires a `retention` duration — set `retention = ...` inside retention { ... } or " +
            "remove the retention block (there is no default retention by design, D20: keep-everything holds until asked)"
    }
    require(cutoff.isPositive()) { "Suspendo retention `retention` must be positive, got $cutoff" }
    require(retention.batchSize > 0) { "Suspendo retention `batchSize` must be positive, got ${retention.batchSize}" }
    require(retention.pruneInterval.isPositive()) {
        "Suspendo retention `pruneInterval` must be positive, got ${retention.pruneInterval}"
    }
    check(journal is RetentionOps) {
        "Suspendo retention requires a journal implementing dev.suspendo.core.RetentionOps " +
            "(${journal::class.qualifiedName} does not) — use a capable backend or remove the retention block"
    }

    val scope = createPollerScope(application, "suspendo-retention-pruner", "Suspendo retention prune failed")

    // One tick of the prune loop: repeats bounded Suspendo.prune calls while a
    // batch pruned exactly batchSize runs (the backlog drains in bounded
    // batches), stopping at RETENTION_MAX_BATCHES_PER_TICK so one tick cannot
    // loop forever on a giant backlog. A failing prune is logged and ends the
    // tick — it never kills the loop and is retried on the next tick.
    suspend fun drainPrunableBatches() {
        repeat(RETENTION_MAX_BATCHES_PER_TICK) {
            val result = runCatching { Suspendo.prune(journal, cutoff.toJavaDuration(), retention.batchSize) }
                .getOrElse { cause ->
                    if (cause is CancellationException) throw cause
                    application.log.error("Suspendo retention prune failed — retrying on the next tick", cause)
                    return
                }
            if (result.prunedRuns < retention.batchSize) return
        }
    }

    application.bindPollerLifecycle(scope, SuspendoRetentionPrunerJobKey) {
        scope.launch {
            while (isActive) {
                drainPrunableBatches()
                delay(retention.pruneInterval)
            }
        }
    }
}
