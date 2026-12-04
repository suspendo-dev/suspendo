package dev.suspendo.spring

import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.WorkflowContext
import java.time.Instant

/**
 * Spring hook registering code-declared schedule handlers for [SchedulePoller] (D16).
 * Applications declare a bean of this type and reconcile specs via `Suspendo.applySchedules`.
 */
public data class SuspendoScheduleHandlers(
    public val handlers: Map<ScheduleId, suspend WorkflowContext.(Instant) -> Unit>,
)

/**
 * Spring hook supplying the workflow resumption callback for [SignalPoller] (D17).
 * Applications declare a bean of this type to opt into Spring-managed signal wakeups.
 */
public fun interface SuspendoSignalResumer {
    /** Re-invokes the workflow whose signal wait [wait] became ready. */
    public suspend fun resume(wait: SignalWaitRecord)
}

/**
 * Spring hook registering code-declared queue consumer specs for [QueuePoller] (D18).
 * Applications declare a bean of this type to opt into Spring-managed queue polling.
 */
public data class SuspendoQueueSpecs(
    public val specs: List<QueueSpec<*>>,
)

/**
 * Spring hook observing every completed retention prune batch (issue #120, D20) —
 * the Micrometer `suspendo.retention.pruned` counter wires in here. Applications
 * (or the Boot metrics autoconfiguration) declare beans of this type; every
 * declared listener is invoked with the honest [PruneResult] of each successful
 * prune, isolated: a failing listener is logged and never stops pruning.
 */
public fun interface SuspendoPruneListener {
    /** Called with the per-table outcome of one bounded prune batch. */
    public suspend fun onPruneResult(result: PruneResult)
}

/**
 * Optional [SchedulePoller], [SignalPoller], [QueuePoller], and scheduled
 * retention pruner ([SuspendoRetentionPruner], issue #120) hosted alongside
 * workers by [SuspendoLifecycle].
 */
public data class SuspendoPollers(
    public val schedulePoller: SchedulePoller? = null,
    public val signalPoller: SignalPoller? = null,
    public val queuePoller: QueuePoller? = null,
    public val retentionPruner: SuspendoRetentionPruner? = null,
)
