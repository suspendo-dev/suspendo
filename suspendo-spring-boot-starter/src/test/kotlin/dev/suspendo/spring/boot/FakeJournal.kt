package dev.suspendo.spring.boot

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Module-local in-memory journal for the specs. Deliberately not the
 * suspendo-test testkit — this module carries its own minimal fake so its
 * tests stay self-contained (the workers idle-poll and never touch the
 * journal until the claim protocol lands).
 */
internal open class FakeJournal : Journal {

    /** Number of step lookups served; lets specs observe that nothing polls the journal yet. */
    val lookups = AtomicInteger()

    override suspend fun lookup(ref: StepRef): StepOutcome? {
        lookups.incrementAndGet()
        return null
    }

    // No run headers exist in this fake: the guarded replay start's touch answers
    // "no header" — the safe first-run verdict (design notes, D20; issue #140).
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}

internal open class PollerCapableFakeJournal(
    private val initialWaits: List<SignalWaitRecord> = emptyList(),
    initialQueueItems: List<QueueItemRecord> = emptyList(),
) : FakeJournal(), ScheduleJournal, SignalJournal, QueueJournal {
    private var polled = false
    private val pendingItems = CopyOnWriteArrayList(initialQueueItems)
    val completedItems = CopyOnWriteArrayList<QueueItemId>()
    override suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord = error("unused")
    override suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord? = null
    override suspend fun listSchedules(): List<ScheduleRecord> = emptyList()
    override suspend fun pauseSchedule(id: ScheduleId): Boolean = false
    override suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean = false
    override suspend fun deleteSchedule(id: ScheduleId): Boolean = false
    override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? = null
    override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) = Unit
    @Suppress("LongParameterList") // overrides ScheduleJournal.backfillSchedule
    override suspend fun backfillSchedule(
        id: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> = emptyList()
    override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
        TriggerScheduleResult.NotFound
    override suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
    ): SendSignalResult = error("unused")
    override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? = null
    override suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = error("unused")
    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> =
        if (!polled) {
            polled = true
            initialWaits
        } else {
            emptyList()
        }
    override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> = emptyList()
    override suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult = error("unused")
    @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        val next = pendingItems.firstOrNull { it.queueName == queueName } ?: return null
        return if (pendingItems.remove(next)) next else null
    }
    override suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration) = Unit
    override suspend fun markWorkflowCompleted(workflowId: WorkflowId) = Unit
    override suspend fun markWorkflowFailed(workflowId: WorkflowId) = Unit
    override suspend fun completeItem(itemId: QueueItemId) {
        completedItems.add(itemId)
    }
    override suspend fun failItem(itemId: QueueItemId) = Unit
    override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) = Unit
    override suspend fun deadLetterItem(itemId: QueueItemId) = Unit
    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = RequeueResult.NOT_FOUND
    override suspend fun pauseQueue(queueName: String): Boolean = false
    override suspend fun resumeQueue(queueName: String): Boolean = false
    override suspend fun isQueuePaused(queueName: String): Boolean = false
    override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long = 0L
    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = null
    override suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> = emptyList()
    override suspend fun queueDepth(queueName: String): Long = pendingItems.count { it.queueName == queueName }.toLong()
}
