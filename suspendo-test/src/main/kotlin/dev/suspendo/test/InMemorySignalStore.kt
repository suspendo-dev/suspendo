package dev.suspendo.test

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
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
    private val waits = HashMap<SignalWaitRef, SignalWaitRecord>()

    @Suppress("LongParameterList") // mirrors SignalJournal.sendSignal
    fun send(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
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
            idempotencyIndex[dedupKey] = id
            return SendSignalResult.Accepted(id)
        }
        val id = nextSignalId++
        signals.add(SignalRecord(id, workflowId, signalName, null, payload, SignalStatus.PENDING))
        SendSignalResult.Accepted(id)
    }

    fun lookupWait(ref: SignalWaitRef): SignalWaitRecord? = synchronized(lock) { waits[ref] }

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
            it.workflowId == ref.workflowId && it.signalName == wait.signalName && it.status == SignalStatus.PENDING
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
                            it.status == SignalStatus.PENDING
                    } ||
                        (wait.deadline != null && !now.isBefore(wait.deadline))
                    )
            }
            .sortedWith(compareBy({ it.ref.workflowId.value }, { it.ref.waitName }))
    }

    fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> = synchronized(lock) {
        signals.filter { it.workflowId == workflowId && (signalName == null || it.signalName == signalName) }
    }
}
