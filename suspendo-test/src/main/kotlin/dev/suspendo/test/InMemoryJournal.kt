package dev.suspendo.test

import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunSummary
import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/**
 * In-memory [Journal] shipped with the testkit — the transactional
 * unique-insert analogue of the Postgres contract (design notes D3):
 * [complete] never overwrites an already-recorded outcome, [fail] records
 * the latest attempt.
 *
 * Deliberately self-contained: the `dev.suspendo.core.InMemoryJournal` lives
 * in suspendo-core's *test* sourceset and is not published, so the testkit
 * carries its own copy until core promotes a shared one.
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
public class InMemoryJournal : Journal, StepStatusCounts, RunListing, SideEffectJournal {

    private val entries = ConcurrentHashMap<StepRef, StepOutcome>()

    private val timers = ConcurrentHashMap<TimerRef, TimerRecord>()

    private val sideEffects = ConcurrentHashMap<StepRef, SideEffectRecord>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = entries[ref]

    override suspend fun markRunning(ref: StepRef) {
        // RUNNING is lease state (design notes D5); nothing durable to record in-memory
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
        entries[ref] = outcome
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
        val candidate = SideEffectRecord(ref, idempotencyKey, SideEffectStatus.INTENT_RECORDED)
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
}
