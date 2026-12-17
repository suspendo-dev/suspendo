package dev.suspendo.test

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyRecord
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowId
import java.time.Instant

/** Thread-safe in-memory state machine backing [InMemoryJournal]'s `SignalJournal` capability (D17). */
internal class InMemorySignalStore(
    private val isWorkflowTerminal: (WorkflowId) -> Boolean,
) {
    private val lock = Any()
    private var nextSignalId: Long = 1L
    private val signals = mutableListOf<SignalRecord>()
    private val idempotencyIndex = HashMap<Triple<WorkflowId, String, String>, Long>()

    /** D19 update expiry per signal row: once [now] passes it the row is terminal (never consumed). */
    private val expirations = HashMap<Long, Instant>()

    private val waits = HashMap<SignalWaitRef, SignalWaitRecord>()

    /** D19 durable reply per wait row: `(replyPayload, repliedAt)` — first reply wins. */
    private val replies = HashMap<SignalWaitRef, Pair<String?, Instant>>()

    @Suppress("LongParameterList") // mirrors SignalJournal.sendSignal + the D19 expires_at knob
    fun send(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant? = null,
    ): SendSignalResult = synchronized(lock) {
        if (isWorkflowTerminal(workflowId)) {
            return SendSignalResult.WorkflowAlreadyTerminal(workflowId)
        }
        if (idempotencyKey != null) {
            val dedupKey = Triple(workflowId, signalName, idempotencyKey)
            val existingId = idempotencyIndex[dedupKey]
            if (existingId != null) {
                return SendSignalResult.Duplicate(existingId)
            }
            val id = nextSignalId++
            signals.add(SignalRecord(id, workflowId, signalName, idempotencyKey, payload, SignalStatus.PENDING))
            if (expiresAt != null) expirations[id] = expiresAt
            idempotencyIndex[dedupKey] = id
            return SendSignalResult.Accepted(id)
        }
        val id = nextSignalId++
        signals.add(SignalRecord(id, workflowId, signalName, null, payload, SignalStatus.PENDING))
        if (expiresAt != null) expirations[id] = expiresAt
        SendSignalResult.Accepted(id)
    }

    fun lookupWait(ref: SignalWaitRef): SignalWaitRecord? = synchronized(lock) { waits[ref] }

    /** Every `WAITING` wait row of [workflowId] in wait-name order — the snapshot's open-wait read (D24). */
    fun openWaitsFor(workflowId: WorkflowId): List<SignalWaitRecord> = synchronized(lock) {
        waits.values
            .filter { it.ref.workflowId == workflowId && it.status == SignalWaitStatus.WAITING }
            .sortedBy { it.ref.waitName }
    }

    @Suppress("LongParameterList") // mirrors SignalJournal.resolveOrRegisterWait
    fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = synchronized(lock) {
        val wait = waits.getOrPut(ref) { SignalWaitRecord(ref, signalName, deadline, SignalWaitStatus.WAITING) }
        if (wait.status != SignalWaitStatus.WAITING) {
            return wait
        }
        val pendingIdx = signals.indexOfFirst {
            it.workflowId == ref.workflowId &&
                it.signalName == wait.signalName &&
                it.status == SignalStatus.PENDING &&
                isConsumable(it.signalId, now)
        }
        if (pendingIdx >= 0) {
            val pending = signals[pendingIdx]
            signals[pendingIdx] = pending.copy(status = SignalStatus.CONSUMED, consumedByWait = ref.waitName)
            val resolved = wait.copy(status = SignalWaitStatus.RESOLVED, resolvedPayload = pending.payload)
            waits[ref] = resolved
            return resolved
        }
        if (wait.deadline != null && !now.isBefore(wait.deadline)) {
            val timedOut = wait.copy(status = SignalWaitStatus.TIMED_OUT)
            waits[ref] = timedOut
            return timedOut
        }
        wait
    }

    fun pollDueWaits(now: Instant): List<SignalWaitRecord> = synchronized(lock) {
        waits.values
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

    fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> = synchronized(lock) {
        signals.filter { it.workflowId == workflowId && (signalName == null || it.signalName == signalName) }
    }

    /** D19: records the reply onto the resolved wait row — first reply wins, replays see ALREADY_REPLIED. */
    fun recordReply(ref: SignalWaitRef, replyPayload: String?, now: Instant): UpdateReplyStatus =
        synchronized(lock) {
            val wait = waits[ref]
            if (wait == null || wait.status != SignalWaitStatus.RESOLVED) {
                return UpdateReplyStatus.NO_WAIT
            }
            if (replies.containsKey(ref)) {
                return UpdateReplyStatus.ALREADY_REPLIED
            }
            replies[ref] = replyPayload to now
            UpdateReplyStatus.RECORDED
        }

    /**
     * D19/D20: resolves [updateId] through its consumption record to the replying
     * wait row — [UpdateReplyLookup.Replied] once the reply is durable,
     * [UpdateReplyLookup.Awaiting] while the row exists but carries none,
     * [UpdateReplyLookup.Missing] when no row exists (retention prune, D20).
     */
    fun lookupReply(updateId: Long): UpdateReplyLookup = synchronized(lock) {
        val update = signals.firstOrNull { it.signalId == updateId } ?: return UpdateReplyLookup.Missing
        val waitName = update.consumedByWait ?: return UpdateReplyLookup.Awaiting
        val reply = replies[SignalWaitRef(update.workflowId, waitName)] ?: return UpdateReplyLookup.Awaiting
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

    /**
     * D20 retention: deletes every signal row of [workflowId] (both statuses — a
     * terminal run consumes nothing more), its idempotency and expiry index
     * entries (a pruned run releases its signal idempotency keys), and every
     * wait row including its durable reply. Returns the deleted signal and
     * wait-row counts as an honest pair.
     */
    fun pruneWorkflow(workflowId: WorkflowId): Pair<Int, Int> = synchronized(lock) {
        val removedSignalIds = signals.filter { it.workflowId == workflowId }.map { it.signalId }.toSet()
        signals.removeAll { it.workflowId == workflowId }
        removedSignalIds.forEach { expirations.remove(it) }
        idempotencyIndex.entries.removeIf { it.key.first == workflowId }
        val removedWaits = waits.keys.filter { it.workflowId == workflowId }
        removedWaits.forEach { waitRef ->
            waits.remove(waitRef)
            replies.remove(waitRef)
        }
        removedSignalIds.size to removedWaits.size
    }

    /** D19: consumable while the backend clock is strictly before `expires_at`; signals (null) always are. */
    private fun isConsumable(signalId: Long, now: Instant): Boolean {
        val expiresAt = expirations[signalId] ?: return true
        return now.isBefore(expiresAt)
    }
}
