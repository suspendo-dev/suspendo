package dev.suspendo.core

import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] mirroring the Postgres contract (M1 dev/test backend).
 * `complete` mirrors the transactional unique insert analogue: an existing
 * [StepOutcome.Completed] is terminal and never overwritten; anything else
 * (absent or a non-terminal [StepOutcome.Failed]) is superseded by the next
 * attempt landing, so a step that failed and later succeeded on replay stays
 * completed.
 *
 * The timer operations (design notes D4) follow [Journal]'s documented
 * contract: `pollDueTimers` delivers `SCHEDULED` timers at or after their
 * deadline without mutating them, and `markTimerFired` consumes a timer.
 *
 * Opts in to the optional [StepStatusCounts] (issue #20) and [RunListing]
 * (issue #26) capabilities, aggregating over the recorded outcomes:
 * [StepStatus.RUNNING] is never reported because [markRunning] records
 * nothing durable in-memory, and listed runs carry no timestamps or leases
 * for the same reason.
 */
// LargeClass: the test backend mirrors the full journal protocol (Journal + timers +
// every optional capability incl. D19 UpdateJournal and D21 EventJournal) in one
// splitting it would scatter the contract it must keep coherent.
@Suppress("LargeClass")
public class InMemoryJournal(
    private val clock: Clock = Clock.system,
) : Journal,
    StepStatusCounts,
    RunListing,
    SideEffectJournal,
    SideEffectResolutionOps,
    ScheduleJournal,
    SignalJournal,
    UpdateJournal,
    EventJournal {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    private val timers = ConcurrentHashMap<TimerRef, TimerRecord>()

    private val sideEffects = ConcurrentHashMap<StepRef, SideEffectRecord>()

    private val scheduleLock = Any()
    private val schedules = LinkedHashMap<ScheduleId, ScheduleRecord>()
    private val workflowHeaders = HashMap<WorkflowId, StepStatus>()

    private val signalLock = Any()
    private var nextSignalId: Long = 1L
    private val signals = mutableListOf<SignalRecord>()
    private val signalIdempotency = HashMap<Triple<WorkflowId, String, String>, Long>()
    private val signalWaits = HashMap<SignalWaitRef, SignalWaitRecord>()

    /** D19 update expiry per signal row: once the clock passes it the row is terminal (never consumed). */
    private val signalExpirations = HashMap<Long, Instant>()

    /** D19 durable reply per wait row: `(replyPayload, repliedAt)` — first reply wins. */
    private val updateReplies = HashMap<SignalWaitRef, Pair<String?, Instant>>()

    /** D21 latest-write-wins event row per `(workflowId, eventName)` — the V9 table in-memory shape. */
    private val events = HashMap<Pair<WorkflowId, String>, WorkflowEventRecord>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // nothing durable to record in-memory; RUNNING state is lease-driven
    }

    /**
     * The guarded replay start's touch (design notes, D20; issue #140): this
     * test backend carries run headers (issue #60 verdicts) but no retention,
     * so the touch answers only whether a header row exists — the freshen side
     * of the operation has nothing to reset here.
     */
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): Boolean =
        synchronized(scheduleLock) { workflowHeaders.containsKey(workflowId) }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        entries.compute(ref) { _, existing ->
            when (existing) {
                is StepOutcome.Completed -> existing
                else -> outcome
            }
        }
    }

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        // a failure never overwrites a recorded Completed (issue #177) — the
        // winner's verdict stands; absent and Failed records take the latest attempt
        entries.compute(ref) { _, existing ->
            when (existing) {
                is StepOutcome.Completed -> existing
                else -> outcome
            }
        }
    }

    override suspend fun statusCounts(): Map<StepStatus, Int> = entries.values.groupingBy {
        when (it) {
            is StepOutcome.Completed -> StepStatus.COMPLETED
            is StepOutcome.Failed -> StepStatus.FAILED
        }
    }.eachCount()

    /** Lists the recorded outcomes grouped per run; no timestamps or leases exist in-memory. */
    override suspend fun runs(): List<RunSummary> =
        entries.entries.groupBy({ it.key.workflowId }) { (_, outcome) ->
            when (outcome) {
                is StepOutcome.Completed -> StepStatus.COMPLETED
                is StepOutcome.Failed -> StepStatus.FAILED
            }
        }.map { (workflowId, statuses) ->
            RunSummary(
                workflowId = workflowId,
                statusCounts = statuses.groupingBy { it }.eachCount(),
                lastActivityAt = null,
                leasedBy = null,
                leaseUntil = null,
            )
        }.sortedBy { it.workflowId.value }

    override suspend fun lookupTimer(ref: TimerRef): TimerRecord? = timers[ref]

    override suspend fun scheduleTimer(record: TimerRecord) {
        timers[record.ref] = record
    }

    override suspend fun pollDueTimers(now: Instant): List<TimerRecord> =
        timers.values
            .filter { it.status == TimerStatus.SCHEDULED && !now.isBefore(it.dueAt) }
            .sortedWith(compareBy({ it.dueAt }, { it.ref.workflowId.value }, { it.ref.name }))

    override suspend fun markTimerFired(ref: TimerRef) {
        timers.compute(ref) { _, existing -> existing?.copy(status = TimerStatus.FIRED) }
    }

    override suspend fun lookupSideEffect(ref: StepRef): SideEffectRecord? = sideEffects[ref]

    override suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration {
        val candidate = SideEffectRecord(
            ref = ref,
            idempotencyKey = idempotencyKey,
            status = SideEffectStatus.INTENT_RECORDED,
            createdAt = clock.now(),
        )
        val existing = sideEffects.putIfAbsent(ref, candidate)
        return if (existing == null) IntentRegistration(candidate, created = true) else IntentRegistration(existing, created = false)
    }

    override suspend fun completeSideEffect(ref: StepRef, payload: String?) {
        sideEffects.computeIfPresent(ref) { _, existing ->
            if (existing.status == SideEffectStatus.COMPLETED) existing
            else existing.copy(status = SideEffectStatus.COMPLETED, payload = payload, errorMessage = null)
        }
    }

    override suspend fun failSideEffect(ref: StepRef, message: String?) {
        sideEffects.computeIfPresent(ref) { _, existing ->
            if (existing.status == SideEffectStatus.COMPLETED) existing
            else existing.copy(status = SideEffectStatus.FAILED, payload = null, errorMessage = message)
        }
    }

    override suspend fun listUnknownSideEffects(): List<SideEffectRecord> =
        sideEffects.values
            .filter { it.status == SideEffectStatus.INTENT_RECORDED }
            .sortedWith(compareBy({ it.createdAt }, { it.ref.workflowId.value }, { it.ref.name }))

    override suspend fun countUnknownSideEffects(): Int =
        sideEffects.values.count { it.status == SideEffectStatus.INTENT_RECORDED }

    override suspend fun resolveCompleted(ref: StepRef, payload: String?): SideEffectResolutionResult =
        resolveSideEffect(ref) { existing ->
            existing.copy(status = SideEffectStatus.COMPLETED, payload = payload, errorMessage = null)
        }

    override suspend fun resolveFailed(ref: StepRef, message: String?): SideEffectResolutionResult =
        resolveSideEffect(ref) { existing ->
            existing.copy(status = SideEffectStatus.FAILED, payload = null, errorMessage = message)
        }

    override suspend fun allowRetry(ref: StepRef): SideEffectResolutionResult =
        resolveSideEffect(ref) { null }

    private fun resolveSideEffect(
        ref: StepRef,
        transition: (SideEffectRecord) -> SideEffectRecord?,
    ): SideEffectResolutionResult {
        var result = SideEffectResolutionResult.NOT_FOUND
        sideEffects.compute(ref) { _, existing ->
            when {
                existing == null -> {
                    result = SideEffectResolutionResult.NOT_FOUND
                    null
                }
                existing.status != SideEffectStatus.INTENT_RECORDED -> {
                    result = SideEffectResolutionResult.ALREADY_RESOLVED
                    existing
                }
                else -> {
                    result = SideEffectResolutionResult.RESOLVED
                    transition(existing)
                }
            }
        }
        return result
    }

    override suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord =
        synchronized(scheduleLock) {
            val reconciled = ScheduleEvaluator.reconcile(schedules[spec.id], spec, now)
            schedules[spec.id] = reconciled
            reconciled
        }

    override suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord? =
        synchronized(scheduleLock) { schedules[id] }

    override suspend fun listSchedules(): List<ScheduleRecord> =
        synchronized(scheduleLock) { schedules.values.sortedBy { it.spec.id.value } }

    override suspend fun pauseSchedule(id: ScheduleId): Boolean = synchronized(scheduleLock) {
        val existing = schedules[id] ?: return false
        if (existing.status != ScheduleStatus.ACTIVE) return false
        schedules[id] = existing.copy(status = ScheduleStatus.PAUSED)
        true
    }

    override suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean = synchronized(scheduleLock) {
        val existing = schedules[id] ?: return false
        if (existing.status != ScheduleStatus.PAUSED) return false
        schedules[id] = ScheduleEvaluator.resume(existing, now)
        true
    }

    override suspend fun deleteSchedule(id: ScheduleId): Boolean =
        synchronized(scheduleLock) { schedules.remove(id) != null }

    override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? {
        synchronized(scheduleLock) {
            while (true) {
                val due = schedules.values
                    .filter { it.status == ScheduleStatus.ACTIVE && it.nextDueAt?.let { dueAt -> !dueAt.isAfter(now) } == true }
                    .minWithOrNull(compareBy<ScheduleRecord>({ it.nextDueAt }, { it.spec.id.value }))
                    ?: return null
                val activeRunning = due.activeWorkflowId?.let { workflowHeaders[it] == StepStatus.RUNNING } == true
                when (val decision = ScheduleEvaluator.evaluateClaim(due, now, activeRunning)) {
                    is ScheduleClaimDecision.Skip -> {
                        schedules[due.spec.id] = due.copy(status = decision.nextStatus, nextDueAt = decision.nextDueAt)
                    }
                    is ScheduleClaimDecision.Fire -> {
                        val alreadyStarted = workflowHeaders.putIfAbsent(decision.workflowId, StepStatus.RUNNING) != null
                        if (alreadyStarted) {
                            schedules[due.spec.id] = due.copy(status = decision.nextStatus, nextDueAt = decision.nextDueAt)
                        } else {
                            schedules[due.spec.id] = due.copy(
                                status = decision.nextStatus,
                                nextDueAt = decision.nextDueAt,
                                lastFiredAt = now,
                                activeWorkflowId = decision.workflowId,
                            )
                            return ClaimedSchedule(due.spec.id, decision.workflowId, decision.scheduledAt)
                        }
                    }
                }
            }
        }
    }

    public suspend fun markWorkflowCompleted(workflowId: WorkflowId) {
        synchronized(scheduleLock) { workflowHeaders[workflowId] = StepStatus.COMPLETED }
    }

    public suspend fun markWorkflowFailed(workflowId: WorkflowId) {
        synchronized(scheduleLock) { workflowHeaders[workflowId] = StepStatus.FAILED }
    }

    override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) {
        if (completed) markWorkflowCompleted(workflowId) else markWorkflowFailed(workflowId)
    }

    @Suppress("LongParameterList") // overrides ScheduleJournal.backfillSchedule
    override suspend fun backfillSchedule(
        id: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> = synchronized(scheduleLock) {
        backfillInMemory(schedules, workflowHeaders, id, from, to, bounds)
    }

    override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
        synchronized(scheduleLock) { triggerInMemory(schedules, workflowHeaders, id, now) }

    @Suppress("LongParameterList")
    override suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
    ): SendSignalResult = synchronized(signalLock) {
        val header = synchronized(scheduleLock) { workflowHeaders[workflowId] }
        if (header == StepStatus.COMPLETED || header == StepStatus.FAILED) {
            return SendSignalResult.WorkflowAlreadyTerminal(workflowId)
        }
        if (idempotencyKey != null) {
            val key = Triple(workflowId, signalName, idempotencyKey)
            val existing = signalIdempotency[key]
            if (existing != null) return SendSignalResult.Duplicate(existing)
            val id = nextSignalId++
            signals.add(SignalRecord(id, workflowId, signalName, idempotencyKey, payload, SignalStatus.PENDING))
            signalIdempotency[key] = id
            return SendSignalResult.Accepted(id)
        }
        val id = nextSignalId++
        signals.add(SignalRecord(id, workflowId, signalName, null, payload, SignalStatus.PENDING))
        SendSignalResult.Accepted(id)
    }

    override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? =
        synchronized(signalLock) { signalWaits[ref] }

    @Suppress("LongParameterList")
    override suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = synchronized(signalLock) {
        val wait = signalWaits.getOrPut(ref) { SignalWaitRecord(ref, signalName, deadline, SignalWaitStatus.WAITING) }
        if (wait.status != SignalWaitStatus.WAITING) return wait
        val idx = signals.indexOfFirst {
            it.workflowId == ref.workflowId &&
                it.signalName == wait.signalName &&
                it.status == SignalStatus.PENDING &&
                isConsumable(it.signalId, now)
        }
        if (idx >= 0) {
            val pending = signals[idx]
            signals[idx] = pending.copy(status = SignalStatus.CONSUMED, consumedByWait = ref.waitName)
            val resolved = wait.copy(status = SignalWaitStatus.RESOLVED, resolvedPayload = pending.payload)
            signalWaits[ref] = resolved
            return resolved
        }
        if (wait.deadline != null && !now.isBefore(wait.deadline)) {
            val timedOut = wait.copy(status = SignalWaitStatus.TIMED_OUT)
            signalWaits[ref] = timedOut
            return timedOut
        }
        wait
    }

    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> = synchronized(signalLock) {
        signalWaits.values
            .filter { wait ->
                wait.status == SignalWaitStatus.WAITING && (
                    signals.any {
                        it.workflowId == wait.ref.workflowId &&
                            it.signalName == wait.signalName &&
                            it.status == SignalStatus.PENDING &&
                            isConsumable(it.signalId, now)
                    } ||
                        (wait.deadline != null && !now.isBefore(wait.deadline))
                    )
            }
            .sortedWith(compareBy({ it.ref.workflowId.value }, { it.ref.waitName }))
    }

    override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> =
        synchronized(signalLock) {
            signals.filter { it.workflowId == workflowId && (signalName == null || it.signalName == signalName) }
        }

    @Suppress("LongParameterList") // mirrors UpdateJournal.sendUpdate
    override suspend fun sendUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateResult = when (val sent = synchronizedUpdate(workflowId, updateName, payload, idempotencyKey, expiresAt)) {
        is SendSignalResult.Accepted -> SendUpdateResult.Accepted(sent.signalId, UpdateHandle(sent.signalId, this))
        is SendSignalResult.Duplicate -> SendUpdateResult.Duplicate(sent.signalId, UpdateHandle(sent.signalId, this))
        is SendSignalResult.WorkflowAlreadyTerminal -> SendUpdateResult.WorkflowAlreadyTerminal(sent.workflowId)
    }

    /** D19: records the reply onto the resolved wait row — first reply wins, replays see ALREADY_REPLIED. */
    override suspend fun recordUpdateReply(
        workflowId: WorkflowId,
        waitName: String,
        replyPayload: String?,
    ): UpdateReplyStatus = synchronized(signalLock) {
        val wait = signalWaits[SignalWaitRef(workflowId, waitName)]
        if (wait == null || wait.status != SignalWaitStatus.RESOLVED) {
            return UpdateReplyStatus.NO_WAIT
        }
        val ref = SignalWaitRef(workflowId, waitName)
        if (updateReplies.containsKey(ref)) {
            return UpdateReplyStatus.ALREADY_REPLIED
        }
        updateReplies[ref] = replyPayload to clock.now()
        UpdateReplyStatus.RECORDED
    }

    /** D19/D20: resolves [updateId] through its consumption record to the replying wait row. */
    override suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup = synchronized(signalLock) {
        val update = signals.firstOrNull { it.signalId == updateId } ?: return UpdateReplyLookup.Missing
        val waitName = update.consumedByWait ?: return UpdateReplyLookup.Awaiting
        val reply = updateReplies[SignalWaitRef(update.workflowId, waitName)] ?: return UpdateReplyLookup.Awaiting
        UpdateReplyLookup.Replied(
            UpdateReplyRecord(
                updateId = updateId,
                workflowId = update.workflowId,
                waitName = waitName,
                replyPayload = reply.first,
                repliedAt = reply.second,
            ),
        )
    }

    /** Upserts the latest event row; the instant comes from the journal clock (D21). */
    override suspend fun publishEventRecord(
        workflowId: WorkflowId,
        eventName: String,
        payload: String?,
    ): WorkflowEventRecord {
        val record = WorkflowEventRecord(workflowId, eventName, payload, clock.now())
        synchronized(signalLock) { events[workflowId to eventName] = record }
        return record
    }

    /** One plain read of the latest row, filtered by the [after] bookmark (D21). */
    override suspend fun pollLatestEvent(
        workflowId: WorkflowId,
        eventName: String,
        after: Instant?,
    ): WorkflowEventRecord? = synchronized(signalLock) {
        events[workflowId to eventName]?.takeIf { after == null || it.publishedAt.isAfter(after) }
    }

    /** Consumable while the journal clock is strictly before `expires_at`; signals (null) always are (D19). */
    private fun isConsumable(signalId: Long, now: Instant): Boolean {
        val expiresAt = signalExpirations[signalId] ?: return true
        return now.isBefore(expiresAt)
    }

    @Suppress("LongParameterList")
    private fun synchronizedUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendSignalResult = synchronized(signalLock) {
        val header = synchronized(scheduleLock) { workflowHeaders[workflowId] }
        if (header == StepStatus.COMPLETED || header == StepStatus.FAILED) {
            return SendSignalResult.WorkflowAlreadyTerminal(workflowId)
        }
        if (idempotencyKey != null) {
            val key = Triple(workflowId, updateName, idempotencyKey)
            val existing = signalIdempotency[key]
            if (existing != null) return SendSignalResult.Duplicate(existing)
            val id = nextSignalId++
            signals.add(SignalRecord(id, workflowId, updateName, idempotencyKey, payload, SignalStatus.PENDING))
            signalIdempotency[key] = id
            if (expiresAt != null) signalExpirations[id] = expiresAt
            return SendSignalResult.Accepted(id)
        }
        val id = nextSignalId++
        signals.add(SignalRecord(id, workflowId, updateName, null, payload, SignalStatus.PENDING))
        if (expiresAt != null) signalExpirations[id] = expiresAt
        SendSignalResult.Accepted(id)
    }
}

@Suppress("LongParameterList")
private fun backfillInMemory(
    schedules: Map<ScheduleId, ScheduleRecord>,
    workflowHeaders: MutableMap<WorkflowId, StepStatus>,
    id: ScheduleId,
    from: Instant,
    to: Instant,
    bounds: BackfillBounds,
): List<ClaimedSchedule> {
    val record = requireNotNull(schedules[id]) { "unknown schedule '$id'" }
    return ScheduleOpsEvaluator.ticksInWindow(record.spec, from, to, bounds).mapNotNull { tick ->
        val wfId = scheduleWorkflowId(id, tick)
        if (workflowHeaders.putIfAbsent(wfId, StepStatus.RUNNING) == null) ClaimedSchedule(id, wfId, tick) else null
    }
}

@Suppress("LongParameterList")
private fun triggerInMemory(
    schedules: MutableMap<ScheduleId, ScheduleRecord>,
    workflowHeaders: MutableMap<WorkflowId, StepStatus>,
    id: ScheduleId,
    now: Instant,
): TriggerScheduleResult {
    val record = schedules[id]
    val activeRunning = record?.spec?.overlap == OverlapPolicy.SKIP &&
        record.activeWorkflowId?.let { workflowHeaders[it] == StepStatus.RUNNING } == true
    return when {
        record == null -> TriggerScheduleResult.NotFound
        record.status != ScheduleStatus.ACTIVE -> TriggerScheduleResult.NotActive(record.status)
        activeRunning -> TriggerScheduleResult.OverlapSkipped(checkNotNull(record.activeWorkflowId))
        else -> {
            val decision = ScheduleOpsEvaluator.evaluateTrigger(record, now)
            if (workflowHeaders.putIfAbsent(decision.workflowId, StepStatus.RUNNING) != null) {
                schedules[id] = record.copy(status = decision.nextStatus, nextDueAt = decision.nextDueAt)
                TriggerScheduleResult.AlreadyTriggered(decision.workflowId)
            } else {
                schedules[id] = record.copy(
                    status = decision.nextStatus,
                    nextDueAt = decision.nextDueAt,
                    lastFiredAt = now,
                    activeWorkflowId = decision.workflowId,
                )
                TriggerScheduleResult.Triggered(ClaimedSchedule(id, decision.workflowId, decision.scheduledAt))
            }
        }
    }
}
