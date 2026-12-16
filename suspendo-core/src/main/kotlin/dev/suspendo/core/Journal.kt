package dev.suspendo.core

import java.time.Instant

/** Identifies one logical workflow run across crashes and restarts. */
@JvmInline
public value class WorkflowId(public val value: String) {
    override fun toString(): String = value
}

/** Identifies one step inside a workflow run; steps are unique by name. */
public data class StepRef(public val workflowId: WorkflowId, public val name: String)

public enum class StepStatus {
    RUNNING,
    COMPLETED,
    FAILED,
}

/**
 * Journal-recorded outcome of a step. [Completed] carries the serialized
 * result payload (design notes, D7: serialized step result payloads) and the
 * step's schema hash (design notes, D10 v2; issue #267). [Failed] carries the
 * failure detail, whether the active retry policy still has attempts
 * remaining ([Failed.retryable], design notes D8), and the 1-based
 * [Failed.attempt] number that failed.
 */
public sealed interface StepOutcome {
    /**
     * A terminal completion. [schemaHash] is the SHA-256 fingerprint of the
     * step's decoded shape (design notes, D10 v2) recorded by the engine's
     * completion path; `null` marks a pre-guardrail row — a completion written
     * before this column existed never carries a hash, and the journal
     * protocol treats NULL as "no schema identity recorded".
     */
    public data class Completed(public val payload: String?, public val schemaHash: String? = null) : StepOutcome
    public data class Failed(
        public val message: String?,
        public val retryable: Boolean,
        public val attempt: Int = 1,
    ) : StepOutcome {
        init {
            require(attempt >= 1) { "attempt must be at least 1, got $attempt" }
        }
    }
}

/** Identifies one durable sleep inside a workflow run; timers are unique by name. */
public data class TimerRef(public val workflowId: WorkflowId, public val name: String)

public enum class TimerStatus {
    /** Scheduled; the poller delivers it once [TimerRecord.dueAt] has passed. */
    SCHEDULED,

    /** Consumed by its workflow run; the poller will never deliver it again. */
    FIRED,
}

/**
 * Journal-recorded durable sleep (design notes, D4). The record is the sleep:
 * appending it ends the run invocation, and the run resumes once the deadline
 * has passed — nothing is parked and no coroutine sleeps.
 */
public data class TimerRecord(
    public val ref: TimerRef,
    public val dueAt: Instant,
    public val status: TimerStatus,
)

/**
 * Timer half of the journal protocol (design notes, D4) — the durable-sleep
 * record model. Carried by [Journal] (every journal backend implements the
 * full protocol), with the timer operations kept in their own interface: the
 * step protocol (D3) and the timer protocol (D4) stay separately readable.
 *
 * The default implementations throw [UnsupportedOperationException] and
 * carry **no behavior**: a storage backend overrides all four operations —
 * the shared timer contract (`AbstractTimerJournalContract` in suspendo-test)
 * pins their canonical cases — and until then durable sleep fails fast at
 * the call site instead of silently misbehaving.
 */
public interface TimerJournal {
    /** Returns the timer recorded for [ref], or `null` if none was scheduled. */
    public suspend fun lookupTimer(ref: TimerRef): TimerRecord? =
        throw UnsupportedOperationException("this journal backend does not implement timers: lookupTimer")

    /**
     * Stores [record] as given, replacing any prior record at the same
     * [TimerRef] (the engine only schedules a timer it observed absent, so
     * replays never overwrite a record they did not schedule).
     */
    public suspend fun scheduleTimer(record: TimerRecord) {
        throw UnsupportedOperationException("this journal backend does not implement timers: scheduleTimer")
    }

    /**
     * Returns every `SCHEDULED` timer whose [TimerRecord.dueAt] is not after
     * [now], ordered by due time, then workflow id and name — the delivery
     * order of a scan is deterministic. The scan **never mutates**: a due
     * record stays `SCHEDULED` until its resumed run consumes it via
     * [markTimerFired], so delivery is at-least-once (a repeated scan
     * re-delivers a timer the resumed run has not consumed yet).
     */
    public suspend fun pollDueTimers(now: Instant): List<TimerRecord> =
        throw UnsupportedOperationException("this journal backend does not implement timers: pollDueTimers")

    /**
     * Marks the timer at [ref] as [TimerStatus.FIRED] — consumed, never
     * polled again. Idempotent; an unknown [TimerRef] is a no-op.
     */
    public suspend fun markTimerFired(ref: TimerRef) {
        throw UnsupportedOperationException("this journal backend does not implement timers: markTimerFired")
    }
}

/**
 * Append-only step journal (design notes, D3). "A step completes exactly once"
 * is guaranteed by the backend via a transactional insert unique on [StepRef];
 * a duplicate [complete] must never overwrite an existing [StepOutcome.Completed].
 *
 * Extends [TimerJournal] (D4): a `Journal` is the full protocol — steps and
 * durable sleeps.
 */
public interface Journal : TimerJournal {
    /** Returns the recorded outcome of the step, if it already completed or failed. */
    public suspend fun lookup(ref: StepRef): StepOutcome?

    public suspend fun markRunning(ref: StepRef)

    public suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed)

    /**
     * Records the failure of the step at [ref]. A failure never overwrites an
     * existing [StepOutcome.Completed] — a completed record is terminal and a
     * stale worker's late failure is a no-op, the winner's verdict stands
     * (issue #177); failures on RUNNING, FAILED, or absent records journal as
     * given.
     */
    public suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed)

    /**
     * Freshens the run-header row of [workflowId] — one statement rewriting the
     * header's `updated_at` to this backend's own clock (Postgres `now()`, the
     * embedded journals' injected [Clock]) **without changing its status** — and
     * returns the touch verdict: a [WorkflowHeaderTouch] carrying the header's
     * admin fence when a header row was found (the `executeUpdate() == 1`
     * semantics — the header exists and is now fresh), `null` when no header row
     * exists for the id.
     *
     * This is the guarded replay start's primitive (design notes, D20; issue
     * #140) **and the admin fence's handle** (issue #223): the fence value rides
     * the same statement as the touch — one atomic read — so the engine can
     * record the fence an invocation observed at its first touch and compare it
     * at every subsequent journaled step write; a mismatch (an
     * [AdminWriteOps] kill or retry committed under the invocation) aborts with
     * [WorkflowFenceChangedException] and the admin verdict stands.
     *
     * Between an invocation's first journaled access and its first
     * [markRunning] — the write that makes the header the prune-excluded
     * RUNNING — the engine touches the header before every journaled access, so
     * a retention prune (D20) can never commit under a replay that has already
     * read the history: any touch committing after a prune transaction's start
     * defeats that prune's `updated_at <= cutoff` re-check, and a touch arriving
     * after it commits finds no header row at all (`null`), which is how the
     * engine detects the amputation and aborts with
     * [WorkflowHistoryPrunedException] instead of writing over emptied history.
     * Every touch also resets the retention clock: a run kept alive by repeated
     * re-invocations stays unprunable while it keeps being re-invoked (accepted
     * and documented in D20). On `Journal` itself, deliberately not behind a
     * capability interface — replay safety is not optional, so every backend
     * implements it (a headerless backend simply answers `null`, the safe
     * first-run verdict).
     */
    public suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch?
}

/**
 * The guarded touch's found-header verdict (design notes, D20; issue #223):
 * the run-header row exists and its monotone admin fence is [fence] — `0`
 * until the first [AdminWriteOps] write (a kill or a retry) bumps it, one
 * bump per admin write. `null` from [Journal.touchWorkflowHeader] is the
 * no-header verdict (a first run, or a pruned run). The fence value is read
 * by the same statement that freshens the header — one atomic observation,
 * the anchor every journaled step write compares against.
 */
@JvmInline
public value class WorkflowHeaderTouch(public val fence: Long)
