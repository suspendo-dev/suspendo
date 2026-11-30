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
 * Opts in to the optional [StepStatusCounts] capability (issue #20): counts
 * mirror the recorded outcomes — [StepStatus.RUNNING] is never reported
 * because [markRunning] records nothing durable in-memory.
 */
public class InMemoryJournal : Journal, StepStatusCounts {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    private val timers = ConcurrentHashMap<TimerRef, TimerRecord>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // nothing durable to record in-memory; RUNNING state is lease-driven
    }

    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        entries.compute(ref) { _, existing ->
            when (existing) {
                is StepOutcome.Completed -> existing
                else -> outcome
            }
        }
    }

    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        entries[ref] = outcome
    }

    override suspend fun statusCounts(): Map<StepStatus, Int> = entries.values.groupingBy {
        when (it) {
            is StepOutcome.Completed -> StepStatus.COMPLETED
            is StepOutcome.Failed -> StepStatus.FAILED
        }
    }.eachCount()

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
}
