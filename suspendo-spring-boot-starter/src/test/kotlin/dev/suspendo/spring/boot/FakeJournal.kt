package dev.suspendo.spring.boot

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.Journal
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
import dev.suspendo.core.WorkflowId
import java.time.Instant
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

    override suspend fun markRunning(ref: StepRef) = Unit

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}

internal open class PollerCapableFakeJournal(
    private val initialWaits: List<SignalWaitRecord> = emptyList(),
) : FakeJournal(), ScheduleJournal, SignalJournal {
    private var polled = false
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
}
