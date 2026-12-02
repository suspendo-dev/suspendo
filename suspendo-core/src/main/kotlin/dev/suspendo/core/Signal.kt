package dev.suspendo.core

import java.time.Instant

/**
 * Identifies one signal wait inside a workflow run; wait names are unique per
 * workflow run (`PRIMARY KEY (workflow_id, wait_name)` in `suspendo_signal_waits`, D17).
 *
 * Multiple distinct waits in the same workflow may listen to the same
 * `signalName` to consume FIFO signals sequentially.
 */
public data class SignalWaitRef(
    public val workflowId: WorkflowId,
    public val waitName: String,
)

/** Lifecycle state of a persisted inbound signal row in `suspendo_signals` (D17). */
public enum class SignalStatus {
    /** Persisted and awaiting consumption by a matching wait. */
    PENDING,

    /** Atomically claimed and delivered to one signal wait. */
    CONSUMED,
}

/** Lifecycle state of a persisted signal wait row in `suspendo_signal_waits` (D17). */
public enum class SignalWaitStatus {
    /** Waiting for a matching `PENDING` signal or deadline expiry. */
    WAITING,

    /** Resolved with a consumed signal payload; terminal for replay determinism (D2). */
    RESOLVED,

    /** Deadline elapsed with no signal delivered; terminal, returns `null` on replay. */
    TIMED_OUT,
}

/** One persisted inbound signal row from `suspendo_signals` (design notes, D17). */
public data class SignalRecord(
    public val signalId: Long,
    public val workflowId: WorkflowId,
    public val signalName: String,
    public val idempotencyKey: String?,
    public val payload: String?,
    public val status: SignalStatus,
    public val consumedByWait: String? = null,
)

/** One persisted signal wait row from `suspendo_signal_waits` (design notes, D17). */
public data class SignalWaitRecord(
    public val ref: SignalWaitRef,
    public val signalName: String,
    public val deadline: Instant?,
    public val status: SignalWaitStatus,
    public val resolvedPayload: String? = null,
)

/** Typed outcome of [Suspendo.sendSignal] / [SignalJournal.sendSignal] (design notes, D17). */
public sealed interface SendSignalResult {

    /** A new `PENDING` signal row was durably inserted with monotonic [signalId]. */
    public data class Accepted(public val signalId: Long) : SendSignalResult

    /**
     * A signal with the same `(workflowId, signalName, idempotencyKey)` was already
     * recorded (`PENDING` or `CONSUMED`); no duplicate row was inserted.
     */
    public data class Duplicate(public val signalId: Long) : SendSignalResult

    /**
     * The target workflow already reached a terminal header (`COMPLETED` or `FAILED`
     * in `suspendo_workflows`); the send was rejected without inserting an orphaned row.
     */
    public data class WorkflowAlreadyTerminal(public val workflowId: WorkflowId) : SendSignalResult
}

/**
 * Thrown when one workflow invocation registers the same signal wait name twice
 * (see [WorkflowContext.awaitSignal] and [WorkflowContext.awaitSignalOrNull]) —
 * wait names key `suspendo_signal_waits` per workflow, mirroring
 * [DuplicateStepException] and [DuplicateTimerException].
 */
public class DuplicateSignalWaitException(
    public val workflowId: WorkflowId,
    public val waitName: String,
) : SuspendoException(
    "Duplicate signal wait name '$waitName' in workflow '$workflowId' — wait names must be unique per workflow run",
)

/**
 * Optional backend capability for durable external signals (design notes, D17).
 *
 * Mirrors [SideEffectJournal] and [ScheduleJournal]: implemented by backends that
 * provision the additive `suspendo_signals` and `suspendo_signal_waits` tables
 * (`PostgresJournal`, `SqliteJournal`, testkit `InMemoryJournal`). Calling
 * [WorkflowContext.awaitSignal], [WorkflowContext.awaitSignalOrNull],
 * [Suspendo.sendSignal], or constructing [SignalPoller] on a journal without this
 * capability fails fast with [UnsupportedOperationException].
 */
public interface SignalJournal {

    /**
     * Persists a `PENDING` signal for `([workflowId], [signalName])` carrying serialized
     * JSON [payload] (D7/D13).
     *
     * - Rejects with [SendSignalResult.WorkflowAlreadyTerminal] if [workflowId] has a
     *   terminal header (`COMPLETED` or `FAILED`) in `suspendo_workflows`. Headerless or
     *   `RUNNING` workflows remain signalable so webhook-before-start races work.
     * - When [idempotencyKey] is non-null and already recorded for
     *   `(workflowId, signalName, idempotencyKey)` (whether `PENDING` or `CONSUMED`),
     *   returns [SendSignalResult.Duplicate] with the original `signalId`.
     * - Otherwise inserts a new `PENDING` row with monotonic `signalId` and returns
     *   [SendSignalResult.Accepted].
     */
    @Suppress("LongParameterList") // D17 signal-send primitive: workflowId, signalName, payload, optional idempotencyKey
    public suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String? = null,
    ): SendSignalResult

    /** Returns the recorded signal wait for [ref], or `null` if none was registered. */
    public suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord?

    /**
     * Single atomic wait-resolution transaction (D17):
     * 1. If a wait row already exists at [ref] with [SignalWaitStatus.RESOLVED] or
     *    [SignalWaitStatus.TIMED_OUT], returns it unchanged without touching
     *    `suspendo_signals` (D2 replay determinism).
     * 2. Otherwise ensures a [SignalWaitStatus.WAITING] row exists at [ref] (pinning
     *    [deadline] once on first insert; never shifting it on replay).
     * 3. Atomically claims the earliest `PENDING` signal for `(workflowId, signalName)`
     *    ordered by `signal_id ASC` (`FOR UPDATE SKIP LOCKED` on Postgres): marks the
     *    signal `CONSUMED` (`consumed_by_wait = ref.waitName`) and transitions the wait
     *    to [SignalWaitStatus.RESOLVED] with the signal's payload.
     * 4. If no `PENDING` signal exists and the pinned deadline has elapsed at [now]
     *    (also gated by database `now()` on Postgres), marks the wait
     *    [SignalWaitStatus.TIMED_OUT].
     * 5. Otherwise leaves the wait [SignalWaitStatus.WAITING] and returns it.
     */
    @Suppress("LongParameterList") // atomic D17 wait-resolution transaction parameters
    public suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord

    /**
     * Read-only at-least-once wakeup scan (D4/D17): returns every [SignalWaitStatus.WAITING]
     * wait that either has at least one matching `PENDING` signal for
     * `(workflow_id, signal_name)` or whose non-null deadline has passed at [now] (and
     * database `now()` on Postgres). Ordered deterministically by `workflow_id ASC,
     * wait_name ASC`. Never mutates.
     */
    public suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord>

    /**
     * Lists signals recorded for [workflowId] (optionally filtered to [signalName]),
     * ordered by `signal_id ASC`.
     */
    public suspend fun listSignals(
        workflowId: WorkflowId,
        signalName: String? = null,
    ): List<SignalRecord>
}
