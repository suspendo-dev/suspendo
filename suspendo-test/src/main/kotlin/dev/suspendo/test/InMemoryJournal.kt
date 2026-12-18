package dev.suspendo.test

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.EventJournal
import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.Journal
import dev.suspendo.core.OverlapPolicy
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.RunSummary
import dev.suspendo.core.ScheduleClaimDecision
import dev.suspendo.core.ScheduleEvaluator
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleOpsEvaluator
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.UpdateHandle
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowEventRecord
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueItemIdFromWorkflowId
import dev.suspendo.core.scheduleWorkflowId
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] shipped with the testkit — the transactional
 * unique-insert analogue of the Postgres contract (design notes D3):
 * [complete] never overwrites an already-recorded outcome, [fail] records
 * the latest attempt for a step that has not completed (issue #177: a failure
 * never overwrites a recorded [StepOutcome.Completed]).
 *
 * Deliberately self-contained: the `dev.suspendo.core.InMemoryJournal` lives
 * in suspendo-core's *test* sourceset and is not published, so the testkit
 * carries its own copy until core promotes a shared one.
 *
 * The timer operations (design notes D4) follow [Journal]'s documented
 * contract: `pollDueTimers` delivers `SCHEDULED` timers at or after their
 * deadline without mutating them, and `markTimerFired` consumes a timer.
 *
 * Opts in to the optional [StepStatusCounts] (issue #20), [RunListing]
 * (issue #26), and [RunQuery] (issue #277) capabilities, aggregating over the
 * recorded outcomes: [StepStatus.RUNNING] is never reported because
 * [markRunning] records nothing durable in-memory, and listed runs carry no
 * timestamps or leases for the same reason.
 */
// LargeClass: the testkit mirrors every backend capability on one in-memory
// class (steps, timers, side effects, schedules, signals, updates, queues,
// events, retention) — splitting it would break the one-journal test seam.
@Suppress("LargeClass")
public class InMemoryJournal(
    private val clock: Clock = Clock.system,
) : Journal,
    StepStatusCounts,
    RunListing,
    RunQuery,
    SideEffectJournal,
    SideEffectResolutionOps,
    ScheduleJournal,
    SignalJournal,
    UpdateJournal,
    QueueJournal,
    EventJournal,
    RetentionOps {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    private val timers = ConcurrentHashMap<TimerRef, TimerRecord>()

    private val sideEffects = ConcurrentHashMap<StepRef, SideEffectRecord>()

    /** One latest-write-wins row per `(workflowId, eventName)` (design notes, D21) — the V9 table's in-memory shape. */
    private val events = ConcurrentHashMap<WorkflowEventKey, WorkflowEventRecord>()

    private val scheduleLock = Any()
    private val schedules = LinkedHashMap<ScheduleId, ScheduleRecord>()

    /**
     * The run-header rows: verdict plus the instant of the last verdict write —
     * the age the [RetentionOps] cutoff is judged against (design notes, D20).
     * Concurrent for the queue claim's lock-free header read (issue #242): the
     * claim holds the queue store's lock and must not take [scheduleLock] under
     * it — the prune path takes the two locks in the opposite order. Writes stay
     * under [scheduleLock] as before; a reader sees either the old or the new
     * verdict, never a torn one.
     */
    private val workflowHeaders = ConcurrentHashMap<WorkflowId, InMemoryRunHeader>()

    private val signalStore = InMemorySignalStore { workflowId ->
        synchronized(scheduleLock) {
            workflowHeaders[workflowId]?.status?.isTerminalStatus() == true
        }
    }

    private val queueStore = InMemoryQueueStore(clock) { workflowId -> workflowHeaders[workflowId]?.status }

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    /**
     * Upserts [ref]'s run-header to `RUNNING` (design notes, D20; issue #140) —
     * the prune-excluded status and the guarded replay start's end marker,
     * mirroring `PostgresJournal.markRunning`'s header write: a run whose step
     * is in flight is a run in flight. `RUNNING` is still lease state (D5) for
     * the step rows — nothing durable is recorded for those in-memory.
     */
    override suspend fun markRunning(ref: StepRef) {
        synchronized(scheduleLock) {
            // The engine verdict keeps the header's admin fence (issue #223 —
            // mirroring the SQL upserts, whose conflict arm never lists fence).
            workflowHeaders[ref.workflowId] = InMemoryRunHeader(
                StepStatus.RUNNING,
                clock.now(),
                workflowHeaders[ref.workflowId]?.fence ?: 0,
            )
        }
    }

    /**
     * Freshens [workflowId]'s run-header on this journal's [Clock] (design
     * notes, D20 — the guarded replay start, issue #140) and returns the fence
     * verdict (issue #223): a [WorkflowHeaderTouch] carrying the header's
     * `fence` when a header row exists (now freshened — the run's retention age
     * has reset), `null` when no header row exists. No status change; the
     * engine aborts a replay on the `null`-after-observation verdict instead of
     * writing over pruned history, and on a fence mismatch at a step write
     * instead of writing over an admin verdict.
     */
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = synchronized(scheduleLock) {
        val existing = workflowHeaders[workflowId] ?: return null
        workflowHeaders[workflowId] = existing.copy(updatedAt = clock.now())
        WorkflowHeaderTouch(existing.fence)
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        // Completed is terminal (never overwritten); a Failed or absent record
        // is superseded by the next attempt's completion — mirrors the engine
        // semantics (see suspendo-core InMemoryJournal) so retries can succeed.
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

    /**
     * Lists the recorded outcomes grouped per run; no timestamps or leases
     * exist in-memory. The issue-#287 [filter] applies the same way the SQL
     * backends apply theirs — in the listing itself, never by trimming an
     * unbounded result — with the documented honest divergence on the cursor:
     * this store records no timestamps, so no run can date itself strictly
     * after a [RunListFilter.since] and a cursor-filtered listing is empty
     * (a fabricated date would break the keyset-pagination contract the
     * filter documents). A [RunListFilter.limit] bounds the grouped listing
     * to the first rows of the same workflow-id order; the store's list is
     * already in memory, so the bound is a plain take — the SQL backends'
     * `LIMIT ?` has no in-memory analogue to forego.
     */
    override suspend fun runs(filter: RunListFilter): List<RunSummary> {
        val since = filter.since
        if (since != null) return emptyList()
        val runs = entries.entries.groupBy({ it.key.workflowId }) { (_, outcome) ->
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
        val limit = filter.limit
        return if (limit != null) runs.take(limit) else runs
    }

    /**
     * The typed per-run snapshot over the recorded rows (design notes, D24):
     * a pure read — nothing is touched, so the header's `updatedAt` (the
     * retention age) never moves. The in-memory journal records no durable
     * RUNNING step rows (RUNNING is lease state, D5) and no per-row
     * timestamps, so a mid-flight run answers a RUNNING header beside its
     * recorded terminal step rows — the honest limitation [RunSummary]
     * documents for this backend. Reads under [scheduleLock] (the header's
     * lock, taken before the signal store's own lock — the prune path's
     * order); `null` when no header and no child rows exist (never started).
     */
    override suspend fun queryRun(workflowId: WorkflowId): RunSnapshot? = synchronized(scheduleLock) {
        val header = workflowHeaders[workflowId]?.let { RunSnapshotHeader(it.status, it.updatedAt, it.fence) }
        val steps = entries.entries
            .filter { it.key.workflowId == workflowId }
            .map { (ref, outcome) ->
                when (outcome) {
                    is StepOutcome.Completed -> RunStepRow(
                        name = ref.name,
                        status = StepStatus.COMPLETED,
                        attempt = 1,
                        retryable = null,
                        errorMessage = null,
                        schemaHash = outcome.schemaHash,
                        updatedAt = null,
                    )
                    is StepOutcome.Failed -> RunStepRow(
                        name = ref.name,
                        status = StepStatus.FAILED,
                        attempt = outcome.attempt,
                        retryable = outcome.retryable,
                        errorMessage = outcome.message,
                        schemaHash = null,
                        updatedAt = null,
                    )
                }
            }
            .sortedBy { it.name }
        val pendingTimers = timers.entries
            .filter { it.key.workflowId == workflowId && it.value.status == TimerStatus.SCHEDULED }
            .map { it.value }
            .sortedBy { it.ref.name }
        val openWaits = signalStore.openWaitsFor(workflowId)
        val started = header != null || steps.isNotEmpty() || pendingTimers.isNotEmpty() || openWaits.isNotEmpty()
        if (!started) null else RunSnapshot(workflowId, header, steps, pendingTimers, openWaits)
    }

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
                val activeRunning = due.activeWorkflowId?.let { workflowHeaders[it]?.status == StepStatus.RUNNING } == true
                when (val decision = ScheduleEvaluator.evaluateClaim(due, now, activeRunning)) {
                    is ScheduleClaimDecision.Skip -> {
                        schedules[due.spec.id] = due.copy(status = decision.nextStatus, nextDueAt = decision.nextDueAt)
                    }
                    is ScheduleClaimDecision.Fire -> {
                        val runningHeader = InMemoryRunHeader(StepStatus.RUNNING, clock.now())
                        val alreadyStarted = workflowHeaders.putIfAbsent(decision.workflowId, runningHeader) != null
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

    /** Finalizes [workflowId]'s run-header to `COMPLETED` (issue #216 boundary verdict; upsert, fence kept — issue #223). */
    override suspend fun markWorkflowCompleted(workflowId: WorkflowId) {
        synchronized(scheduleLock) {
            workflowHeaders[workflowId] = InMemoryRunHeader(
                StepStatus.COMPLETED,
                clock.now(),
                workflowHeaders[workflowId]?.fence ?: 0,
            )
        }
    }

    /** Finalizes [workflowId]'s run-header to `FAILED` (issue #216 failure verdict; upsert, fence kept — issue #223). */
    override suspend fun markWorkflowFailed(workflowId: WorkflowId) {
        synchronized(scheduleLock) {
            workflowHeaders[workflowId] = InMemoryRunHeader(
                StepStatus.FAILED,
                clock.now(),
                workflowHeaders[workflowId]?.fence ?: 0,
            )
        }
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
        backfillInMemory(schedules, workflowHeaders, clock.now(), id, from, to, bounds)
    }

    override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
        synchronized(scheduleLock) { triggerInMemory(schedules, workflowHeaders, id, now) }

    @Suppress("LongParameterList") // overrides SignalJournal.sendSignal
    override suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
    ): SendSignalResult = signalStore.send(workflowId, signalName, payload, idempotencyKey)

    override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? = signalStore.lookupWait(ref)

    @Suppress("LongParameterList") // overrides SignalJournal.resolveOrRegisterWait
    override suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = signalStore.resolveOrRegisterWait(ref, signalName, deadline, now)

    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> = signalStore.pollDueWaits(now)

    override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> =
        signalStore.listSignals(workflowId, signalName)

    /** Persists a `PENDING` update (a signal row with an `expires_at` bound) and hands out its handle (D19). */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdate
    override suspend fun sendUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateResult = when (val sent = signalStore.send(workflowId, updateName, payload, idempotencyKey, expiresAt)) {
        is SendSignalResult.Accepted -> SendUpdateResult.Accepted(sent.signalId, UpdateHandle(sent.signalId, this))
        is SendSignalResult.Duplicate -> SendUpdateResult.Duplicate(sent.signalId, UpdateHandle(sent.signalId, this))
        is SendSignalResult.WorkflowAlreadyTerminal -> SendUpdateResult.WorkflowAlreadyTerminal(sent.workflowId)
    }

    /**
     * Update-with-start (D24): the terminal check and the header claim (the in-memory
     * `ON CONFLICT DO NOTHING` — `putIfAbsent`) run in one [scheduleLock] hold, so the
     * racing-start decision is atomic exactly like the SQL claim; the D19 update-row
     * insert then runs through the signal store's own lock, because the store's terminal
     * callback re-enters [scheduleLock] from inside the store lock and no path may take
     * the store lock under [scheduleLock]. The claim has already committed once
     * [signalStore.send] runs, so on the claimed header every send outcome maps to
     * [SendUpdateWithStartResult.Started] (a keyed dedup hit still names the original
     * row — dedup rules unchanged; the body the caller runs on this arm consumes it); a
     * claim loser maps byte-for-byte D19 to `Buffered` / `Duplicate`, and a terminal
     * verdict that landed between the phases answers the typed rejection.
     */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdateWithStart
    override suspend fun sendUpdateWithStart(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateWithStartResult {
        val claimed = synchronized(scheduleLock) {
            val existing = workflowHeaders[workflowId]
            if (existing?.status?.isTerminalStatus() == true) {
                return SendUpdateWithStartResult.WorkflowAlreadyTerminal(workflowId)
            }
            // The claim: a pruned id (no row) starts again; an existing RUNNING header
            // conflicts to "not claimed" — that loser reduces to the buffered arm.
            workflowHeaders.putIfAbsent(workflowId, InMemoryRunHeader(StepStatus.RUNNING, clock.now())) == null
        }
        return when (val sent = signalStore.send(workflowId, updateName, payload, idempotencyKey, expiresAt)) {
            is SendSignalResult.WorkflowAlreadyTerminal -> SendUpdateWithStartResult.WorkflowAlreadyTerminal(workflowId)
            is SendSignalResult.Accepted ->
                if (claimed) SendUpdateWithStartResult.Started(sent.signalId, UpdateHandle(sent.signalId, this))
                else SendUpdateWithStartResult.Buffered(sent.signalId, UpdateHandle(sent.signalId, this))
            is SendSignalResult.Duplicate ->
                if (claimed) SendUpdateWithStartResult.Started(sent.signalId, UpdateHandle(sent.signalId, this))
                else SendUpdateWithStartResult.Duplicate(sent.signalId, UpdateHandle(sent.signalId, this))
        }
    }

    /** Records the reply onto the resolved wait row, first reply wins (D19). */
    override suspend fun recordUpdateReply(
        workflowId: WorkflowId,
        waitName: String,
        replyPayload: String?,
    ): UpdateReplyStatus = signalStore.recordReply(SignalWaitRef(workflowId, waitName), replyPayload, clock.now())

    /** Resolves [updateId] through its consumption record to the replying wait row (D19/D20). */
    override suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup = signalStore.lookupReply(updateId)

    /** Persists a PENDING queue item, refusing past a declared [maxDepth] (D22, issue #167). */
    override suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult = queueStore.enqueue(queueName, payload, deduplicationKey, priority, maxDepth)

    @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: java.time.Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? = queueStore.claimNextItem(queueName, maxConcurrency, workerId, leaseDuration, maxLaunchesPerSecond)

    override suspend fun completeItem(itemId: QueueItemId) {
        queueStore.finishItem(itemId, QueueItemStatus.COMPLETED)
    }

    override suspend fun failItem(itemId: QueueItemId) {
        queueStore.finishItem(itemId, QueueItemStatus.FAILED)
    }

    override suspend fun retryItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        queueStore.retryItem(itemId, retryDelay)
    }

    /**
     * Parks [itemId] to PENDING with its attempt budget untouched (issue #216)
     * — the yield-park twin of [retryItem]; the concurrency slot releases
     * immediately.
     */
    override suspend fun parkItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        queueStore.parkItem(itemId, retryDelay)
    }

    override suspend fun deadLetterItem(itemId: QueueItemId) {
        queueStore.deadLetterItem(itemId)
    }

    /** Returns a terminal `FAILED`/`DEAD` item to `PENDING` at the FIFO tail (issue #122). */
    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = queueStore.requeueItem(itemId)

    /** Pauses claiming in [queueName] — the dispatch gate inside [claimNextItem] (issue #291). */
    override suspend fun pauseQueue(queueName: String): Boolean = queueStore.pauseQueue(queueName)

    /** Clears [queueName]'s pause flag so claiming resumes (issue #291). */
    override suspend fun resumeQueue(queueName: String): Boolean = queueStore.resumeQueue(queueName)

    /** The persisted pause flag read — `false` for unknown and never-paused queues (issue #291). */
    override suspend fun isQueuePaused(queueName: String): Boolean = queueStore.isQueuePaused(queueName)

    /** Bounded per-status item count for gauges and admin listings (issue #122). */
    override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long =
        queueStore.countQueueItems(queueName, status)

    /** Returns the persisted queue item for [itemId], or `null` when it does not exist (D18, issue #108). */
    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = queueStore.getItem(itemId)

    /** Lists queue items in insertion order, with an optional row cap honored during the scan (issue #136). */
    override suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> = queueStore.listQueueItems(queueName, status, limit)

    override suspend fun queueDepth(queueName: String): Long = queueStore.queueDepth(queueName)

    /** Upserts the latest event row — the map's put **is** the latest-write-wins write; instant from the journal clock (D21). */
    override suspend fun publishEventRecord(
        workflowId: WorkflowId,
        eventName: String,
        payload: String?,
    ): WorkflowEventRecord {
        val record = WorkflowEventRecord(workflowId, eventName, payload, clock.now())
        events[WorkflowEventKey(workflowId, eventName)] = record
        return record
    }

    /** One plain read of the latest row, filtered by the [after] bookmark (D21). */
    override suspend fun pollLatestEvent(
        workflowId: WorkflowId,
        eventName: String,
        after: Instant?,
    ): WorkflowEventRecord? =
        events[WorkflowEventKey(workflowId, eventName)]?.takeIf { after == null || it.publishedAt.isAfter(after) }

    /**
     * Test seam for the shared events contract (D21): the number of stored rows for
     * `(workflowId, eventName)` — 0 or 1, because the map key **is** the storage PK.
     */
    internal suspend fun storedEventRowCount(workflowId: WorkflowId, eventName: String): Int =
        if (events.containsKey(WorkflowEventKey(workflowId, eventName))) 1 else 0

    /**
     * The cheap retention dry run (design notes, D20): terminal runs whose
     * header write is older than the cutoff, judged by the journal's own
     * [clock] — the embedded-backend divergence from the SQL backends'
     * database clock.
     */
    override suspend fun countPrunable(retention: java.time.Duration): Int = synchronized(scheduleLock) {
        val cutoff = clock.now().minus(retention)
        workflowHeaders.values.count { it.status.isTerminalStatus() && !it.updatedAt.isAfter(cutoff) }
    }

    /**
     * Deletes at most [batchSize] prunable terminal runs, oldest header write
     * first (design notes, D20): children first (steps, timers, signals and
     * waits, resolved side effects — `INTENT_RECORDED` rows excluded — and
     * queue items), the header removed last. The whole per-run prune runs
     * under [scheduleLock], the in-memory analogue of the SQL backends'
     * per-run transaction: nothing interleaves, so a header is never outlived
     * by its children and the counts are the rows actually removed.
     */
    override suspend fun prune(retention: java.time.Duration, batchSize: Int): PruneResult =
        synchronized(scheduleLock) {
            require(!retention.isNegative) { "retention must not be negative, got $retention" }
            require(batchSize > 0) { "batchSize must be positive, got $batchSize" }
            val cutoff = clock.now().minus(retention)
            val candidates = workflowHeaders
                .filterValues { it.isPrunable(cutoff) }
                .keys
                .sortedWith(compareBy({ workflowHeaders.getValue(it).updatedAt }, { it.value }))
                .take(batchSize)
            var prunedRuns = 0
            var stepsDeleted = 0
            var timersDeleted = 0
            var signalsDeleted = 0
            var signalWaitsDeleted = 0
            var sideEffectsDeleted = 0
            var queueItemsDeleted = 0
            var eventsDeleted = 0
            for (workflowId in candidates) {
                // Re-check under the same lock (the in-memory analogue of the
                // D20 header re-check): the header must still be terminal and
                // past the cutoff when this run's deletes begin.
                if (workflowHeaders[workflowId]?.isPrunable(cutoff) != true) continue
                val removedSteps = entries.keys.filter { it.workflowId == workflowId }
                removedSteps.forEach { entries.remove(it) }
                stepsDeleted += removedSteps.size
                val removedTimers = timers.keys.filter { it.workflowId == workflowId }
                removedTimers.forEach { timers.remove(it) }
                timersDeleted += removedTimers.size
                val (runSignalsDeleted, runWaitsDeleted) = signalStore.pruneWorkflow(workflowId)
                signalsDeleted += runSignalsDeleted
                signalWaitsDeleted += runWaitsDeleted
                val removedSideEffects = sideEffects.keys.filter {
                    it.workflowId == workflowId && sideEffects[it]?.status != SideEffectStatus.INTENT_RECORDED
                }
                removedSideEffects.forEach { sideEffects.remove(it) }
                sideEffectsDeleted += removedSideEffects.size
                queueItemsDeleted += queueStore.pruneWorkflow(workflowId)
                val removedEvents = events.keys.filter { it.workflowId == workflowId }
                removedEvents.forEach { events.remove(it) }
                eventsDeleted += removedEvents.size
                workflowHeaders.remove(workflowId)
                prunedRuns++
            }
            PruneResult(
                prunedRuns = prunedRuns,
                stepsDeleted = stepsDeleted,
                timersDeleted = timersDeleted,
                signalsDeleted = signalsDeleted,
                signalWaitsDeleted = signalWaitsDeleted,
                sideEffectsDeleted = sideEffectsDeleted,
                queueItemsDeleted = queueItemsDeleted,
                eventsDeleted = eventsDeleted,
            )
        }

    /**
     * Test seam for the shared retention contract (design notes, D20): rewrites
     * [workflowIds]' header write instants to be older than [olderThan] as of the
     * journal's own clock, so `prune(retention = olderThan)` selects them — the
     * in-memory analogue of the Postgres spec aging `updated_at` in SQL.
     */
    internal suspend fun ageWorkflowHeaders(workflowIds: Collection<WorkflowId>, olderThan: java.time.Duration) {
        synchronized(scheduleLock) {
            val agedAt = clock.now().minus(olderThan).minusSeconds(1)
            for (workflowId in workflowIds) {
                workflowHeaders[workflowId]?.let { header ->
                    workflowHeaders[workflowId] = header.copy(updatedAt = agedAt)
                }
            }
        }
    }

    /**
     * Test seam for the shared run-fence contract (issue #223): bumps
     * [workflowIds]' stored fence by [delta] — the in-memory analogue of one
     * admin write's bump. This journal carries no
     * [dev.suspendo.core.AdminWriteOps] capability (the documented posture for
     * lease-less backends), so the shared contract drives the fence movement
     * through this seam and the engine-side anchor-and-compare is what the
     * contract pins.
     */
    internal suspend fun bumpWorkflowFences(workflowIds: Collection<WorkflowId>, delta: Long = 1) {
        synchronized(scheduleLock) {
            for (workflowId in workflowIds) {
                workflowHeaders[workflowId]?.let { header ->
                    workflowHeaders[workflowId] = header.copy(fence = header.fence + delta)
                }
            }
        }
    }

    /**
     * Test seam for the shared queue lifecycle contract (issue #242): flips
     * [workflowIds]' stored header back to `RUNNING` and requeues each id's
     * derived originating queue item (the #216 id parse) — the in-memory
     * analogue of `AdminWriteOps.retry`'s two queue halves, header reopen plus
     * the FAILED/DEAD requeue arm (retry reopens the header so the queue
     * claim's terminal-header anti-join admits the run's item again, and the
     * #245 dead-lettered parked item re-enters PENDING). This journal carries
     * no [dev.suspendo.core.AdminWriteOps] capability (the documented posture
     * for lease-less backends), so the contract drives the retry through this
     * seam; the fence is untouched. The requeue is best-effort: a RUNNING item
     * (the #242 crashed-worker case) is refused and left unchanged.
     */
    internal suspend fun reopenWorkflowHeaders(workflowIds: Collection<WorkflowId>) {
        synchronized(scheduleLock) {
            for (workflowId in workflowIds) {
                workflowHeaders[workflowId]?.let { header ->
                    workflowHeaders[workflowId] = header.copy(status = StepStatus.RUNNING, updatedAt = clock.now())
                }
                queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
                    queueStore.requeueItem(itemId)
                }
            }
        }
    }

    /**
     * Test seam for the shared queue lifecycle contract (issue #245): the kill
     * analogue — the header-verdict write plus the parked-item derivation (the
     * #216 id parse) and its PENDING-only dead-letter, under the header lock
     * like every header write (the store lock is taken inside, the same order
     * the prune path uses), mirroring what the real `AdminWriteOps.kill`
     * commits on Postgres. This journal carries no
     * [dev.suspendo.core.AdminWriteOps] capability (the documented posture for
     * lease-less backends), so the contract drives the kill through this seam;
     * the fence is untouched.
     */
    internal suspend fun killWorkflowRuns(workflowIds: Collection<WorkflowId>) {
        synchronized(scheduleLock) {
            for (workflowId in workflowIds) {
                workflowHeaders[workflowId] = InMemoryRunHeader(
                    StepStatus.FAILED,
                    clock.now(),
                    workflowHeaders[workflowId]?.fence ?: 0,
                )
                queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
                    queueStore.deadLetterPendingItem(itemId)
                }
            }
        }
    }

    /** The D20 prunable gate: a terminal verdict whose write is not after the cutoff. */
    private fun InMemoryRunHeader.isPrunable(cutoff: Instant): Boolean =
        status.isTerminalStatus() && !updatedAt.isAfter(cutoff)
}

@Suppress("LongParameterList") // internal in-memory store helper keeping InMemoryJournal concise
private fun backfillInMemory(
    schedules: Map<ScheduleId, ScheduleRecord>,
    workflowHeaders: MutableMap<WorkflowId, InMemoryRunHeader>,
    now: Instant,
    id: ScheduleId,
    from: Instant,
    to: Instant,
    bounds: BackfillBounds,
): List<ClaimedSchedule> {
    val record = requireNotNull(schedules[id]) { "unknown schedule '$id'" }
    return ScheduleOpsEvaluator.ticksInWindow(record.spec, from, to, bounds).mapNotNull { tick ->
        val wfId = scheduleWorkflowId(id, tick)
        if (workflowHeaders.putIfAbsent(wfId, InMemoryRunHeader(StepStatus.RUNNING, now)) == null) {
            ClaimedSchedule(id, wfId, tick)
        } else {
            null
        }
    }
}

@Suppress("LongParameterList") // internal in-memory store helper keeping InMemoryJournal concise
private fun triggerInMemory(
    schedules: MutableMap<ScheduleId, ScheduleRecord>,
    workflowHeaders: MutableMap<WorkflowId, InMemoryRunHeader>,
    id: ScheduleId,
    now: Instant,
): TriggerScheduleResult {
    val record = schedules[id]
    val activeRunning = record?.spec?.overlap == OverlapPolicy.SKIP &&
        record.activeWorkflowId?.let { workflowHeaders[it]?.status == StepStatus.RUNNING } == true
    return when {
        record == null -> TriggerScheduleResult.NotFound
        record.status != ScheduleStatus.ACTIVE -> TriggerScheduleResult.NotActive(record.status)
        activeRunning -> TriggerScheduleResult.OverlapSkipped(checkNotNull(record.activeWorkflowId))
        else -> {
            val decision = ScheduleOpsEvaluator.evaluateTrigger(record, now)
            val runningHeader = InMemoryRunHeader(StepStatus.RUNNING, now)
            if (workflowHeaders.putIfAbsent(decision.workflowId, runningHeader) != null) {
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

/**
 * One run-header row as the in-memory journal stores it: the workflow-level
 * verdict, the instant that verdict was written — the header's age is what
 * the [dev.suspendo.core.RetentionOps] cutoff is judged against (design notes, D20),
 * mirroring `suspendo_workflows.updated_at` on the SQL backends — and the
 * monotone admin fence (issue #223) the guarded access anchors and compares,
 * mirroring `suspendo_workflows.fence`. The testkit journal carries no
 * [dev.suspendo.core.AdminWriteOps] capability (the documented posture for
 * lease-less backends), so the fence only moves through [bumpWorkflowFences].
 */
private data class InMemoryRunHeader(val status: StepStatus, val updatedAt: Instant, val fence: Long = 0)

/** The V9 event row's storage key: one latest-write-wins row per `(workflowId, eventName)` (D21). */
private data class WorkflowEventKey(val workflowId: WorkflowId, val eventName: String)

/** A header is terminal when its verdict is `COMPLETED` or `FAILED` — the D20 prunable gate. */
private fun StepStatus.isTerminalStatus(): Boolean = this == StepStatus.COMPLETED || this == StepStatus.FAILED
