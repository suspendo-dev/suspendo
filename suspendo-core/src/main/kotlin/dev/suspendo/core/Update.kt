package dev.suspendo.core

import kotlinx.coroutines.delay as coroutineDelay
import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toKotlinDuration

/** Default interval between two reply polls of [UpdateHandle.reply] (the D18 `enqueueAndAwait` convention). */
@PublishedApi
internal const val DEFAULT_UPDATE_REPLY_POLL_MILLIS: Long = 500L

/**
 * Outcome of recording a reply for one update wait via
 * [WorkflowContext.replyUpdate] / [UpdateJournal.recordUpdateReply] (design notes, D19).
 */
public enum class UpdateReplyStatus {

    /** The reply was written onto the resolved wait row (first reply wins). */
    RECORDED,

    /**
     * A reply already exists on the wait row; the new one was **not** written.
     * Replay determinism (D2): a replayed [WorkflowContext.replyUpdate] lands here
     * and must be treated as success so every replay observes the same reply.
     */
    ALREADY_REPLIED,

    /**
     * No replyable wait exists for `(workflowId, waitName)`: the row is absent, or it
     * is not [SignalWaitStatus.RESOLVED] (never awaited, or timed out — the consumer
     * moved on without consuming an update).
     */
    NO_WAIT,
}

/** One persisted update reply, read back by [UpdateHandle.reply]'s poll loop (design notes, D19). */
public data class UpdateReplyRecord(
    public val updateId: Long,
    public val workflowId: WorkflowId,
    public val waitName: String,
    public val replyPayload: String?,

    /** Non-null once the reply is durable — `null` means "consumed, not yet replied". */
    public val repliedAt: Instant?,
)

/**
 * Widened outcome of [UpdateJournal.lookupUpdateReply] — the update-side poller
 * contract (design notes, D20, question 5). The pre-D20 nullable return made
 * "not yet replied" and "row gone" indistinguishable, so a caller polling a row
 * that journal retention pruned would spin until its own timeout and then read
 * a timeout `null`. The sealed result lets the poll tell the cases apart:
 *
 * - [Awaiting] — the update row exists but carries no durable reply yet (still
 *   `PENDING`, consumed but unanswered): keep polling until the deadline.
 * - [Replied] — the reply is durable on the replying wait row; [record] holds it.
 * - [Missing] — no row exists for the update id. For a handle obtained from
 *   [SendUpdateResult.Accepted] / [SendUpdateResult.Duplicate] the update
 *   provably existed, so this is always "vanished after seen" — a retention
 *   prune — and [UpdateHandle.reply] raises [UpdateReplyPrunedException]
 *   immediately, never a spin.
 *
 * `null` stays reserved for **timeout** in every `…OrNull` variant of
 * [UpdateHandle.reply]; a pruned reply is a typed failure, never a `null`.
 */
public sealed interface UpdateReplyLookup {

    /** The update row exists but carries no durable reply yet — keep polling until the deadline. */
    public data object Awaiting : UpdateReplyLookup

    /** The reply is durable on the replying wait row; [record] carries the persisted reply. */
    public data class Replied(public val record: UpdateReplyRecord) : UpdateReplyLookup

    /**
     * No update row exists for the polled id: the row was pruned by journal
     * retention (D20) — for a handle from [SendUpdateResult.Accepted] /
     * [SendUpdateResult.Duplicate] the update provably existed ("vanished after
     * seen") — or the id never belonged to a persisted update.
     */
    public data object Missing : UpdateReplyLookup
}

/**
 * Typed outcome of [Suspendo.sendUpdate] / [UpdateJournal.sendUpdate] (design notes, D19),
 * mirroring [SendSignalResult].
 */
public sealed interface SendUpdateResult {

    /**
     * A new `PENDING` update row was durably inserted with monotonic [updateId];
     * [handle] polls the durable reply once the workflow consumes the update and
     * replies ([WorkflowContext.replyUpdate]).
     */
    public data class Accepted(public val updateId: Long, public val handle: UpdateHandle) : SendUpdateResult

    /**
     * An update with the same `(workflowId, updateName, idempotencyKey)` was already
     * recorded (`PENDING` or consumed); no duplicate row was inserted and [handle]
     * points at the **original** update — both callers read the same journaled reply.
     */
    public data class Duplicate(public val updateId: Long, public val handle: UpdateHandle) : SendUpdateResult

    /**
     * The target workflow already reached a terminal header (`COMPLETED` or `FAILED`
     * in `suspendo_workflows`); the send was rejected without inserting an orphaned row.
     */
    public data class WorkflowAlreadyTerminal(public val workflowId: WorkflowId) : SendUpdateResult
}

/**
 * Caller-side handle for one persisted update (design notes, D19): returned inside
 * [SendUpdateResult.Accepted] / [SendUpdateResult.Duplicate] by [Suspendo.sendUpdate],
 * and the only way to await the workflow's journaled reply.
 *
 * The reply wait is a plain polling loop over the durable reply column (the DBOS
 * `get_event` pattern) — deliberately **not** the D17 yield machinery, because the
 * caller is ordinary application code (an HTTP handler, a test) with no journal to
 * replay. Two exclusions follow, mirroring Temporal's documented rule:
 *
 * 1. **Never call [reply] inside a workflow body.** A poll is not journaled, so a
 *    crash-replayed workflow would re-poll non-deterministically (D1/D2). Inside
 *    workflow code the result channel is [WorkflowContext.replyUpdate] writing the
 *    reply, and the caller side is [reply] from outside the run.
 * 2. **Workflow-to-workflow request/response composes from two signals** (a request
 *    signal + a reply signal, D17) — not from a workflow polling another workflow's
 *    reply, which would keep both runs alive for the whole round trip.
 */
public class UpdateHandle(
    public val updateId: Long,
    @PublishedApi internal val journal: UpdateJournal,
) {

    /**
     * Polls the durable reply column every [pollInterval] until the workflow's reply
     * arrives, the injected [clock] passes `clock.now() + [timeout]`, or never for an
     * unbounded timeout ([Duration] is always finite — pass a large duration for
     * effectively-unbounded waits). Returns the decoded reply, or `null` **only** on
     * timeout — an update that expired unconsumed never receives a reply and surfaces
     * as the same timeout `null` (the D18 `enqueueAndAwaitOrNull` convention).
     *
     * A reply row that journal retention pruned mid-poll is **not** a timeout: the
     * polled update provably existed (this handle came from
     * [SendUpdateResult.Accepted] / [SendUpdateResult.Duplicate]), so the lookup's
     * [UpdateReplyLookup.Missing] — "vanished after seen" (design notes, D20) —
     * raises [UpdateReplyPrunedException] immediately, never a spin until the bound.
     *
     * Both deadline halves of the update deadline pair are independent: this caller
     * poll bound, and the workflow-side wait deadline pinned by
     * [WorkflowContext.awaitUpdateOrNull] (D17) — either side expiring does not move
     * the other. See the class KDoc for the two structural exclusions.
     */
    // LongParameterList: pollInterval, clock, and codec are independent D19/D7 producer knobs
    // with production defaults; callers use named arguments (same rationale as sendSignal).
    @Suppress("LongParameterList")
    public suspend inline fun <reified R> reply(
        timeout: Duration,
        pollInterval: Duration = Duration.ofMillis(DEFAULT_UPDATE_REPLY_POLL_MILLIS),
        clock: Clock = Clock.system,
        codec: StepCodec = JsonStepCodec(),
    ): R? = reply(timeout, serializer<R>(), pollInterval, clock, codec)

    /**
     * [reply] with [timeout] and [pollInterval] in `kotlin.time.Duration` (design notes,
     * D23). The required [timeout] already selects this overload, so [pollInterval] keeps
     * its default. Converts and delegates to the `java.time` original; a non-finite
     * [timeout] or [pollInterval] fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend inline fun <reified R> reply(
        timeout: KotlinDuration,
        pollInterval: KotlinDuration = DEFAULT_UPDATE_REPLY_POLL_MILLIS.milliseconds,
        clock: Clock = Clock.system,
        codec: StepCodec = JsonStepCodec(),
    ): R? = reply(
        timeout.toFiniteJavaDuration("timeout"),
        pollInterval.toFiniteJavaDuration("pollInterval"),
        clock,
        codec,
    )

    /**
     * Explicit-serializer overload of [reply] (design notes, D7) for callers holding a
     * [KSerializer] directly; the injectable [delayFn] paces the poll loop the same way
     * [Suspendo.workflow]'s retry delay does (D8) — the virtual-time seam under test.
     */
    // LongParameterList: pollInterval, clock, codec, and delayFn are independent D19/D7
    // producer knobs with production defaults; callers use named arguments.
    @Suppress("LongParameterList")
    public suspend fun <R> reply(
        timeout: Duration,
        serializer: KSerializer<R>,
        pollInterval: Duration = Duration.ofMillis(DEFAULT_UPDATE_REPLY_POLL_MILLIS),
        clock: Clock = Clock.system,
        codec: StepCodec = JsonStepCodec(),
        delayFn: suspend (Duration) -> Unit = { coroutineDelay(it.toKotlinDuration()) },
    ): R? {
        require(!timeout.isNegative) { "reply timeout must not be negative, got $timeout" }
        require(!pollInterval.isNegative && !pollInterval.isZero) {
            "reply pollInterval must be positive, got $pollInterval"
        }
        val deadline = clock.now().plus(timeout)
        while (true) {
            // Vanished after seen (D20): the polled update provably existed when this
            // handle was issued, so a missing row mid-poll is always a retention prune —
            // typed failure, no spin; `null` stays reserved for the timeout.
            when (val lookup = journal.lookupUpdateReply(updateId)) {
                is UpdateReplyLookup.Replied -> return decodeReplyPayload(lookup.record, serializer, codec)
                is UpdateReplyLookup.Missing -> throw UpdateReplyPrunedException(updateId)
                is UpdateReplyLookup.Awaiting -> Unit
            }
            if (!clock.now().isBefore(deadline)) return null
            delayFn(pollInterval)
        }
    }

    /**
     * Explicit-serializer [reply] with [timeout] and [pollInterval] in `kotlin.time.Duration`
     * (design notes, D23): the reified twin's contract, and its virtual-time seam — the
     * injectable [delayFn] paces the poll loop in `kotlin.time.Duration` too. Converts and
     * delegates to the `java.time` original.
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend fun <R> reply(
        timeout: KotlinDuration,
        serializer: KSerializer<R>,
        pollInterval: KotlinDuration = DEFAULT_UPDATE_REPLY_POLL_MILLIS.milliseconds,
        clock: Clock = Clock.system,
        codec: StepCodec = JsonStepCodec(),
        delayFn: suspend (KotlinDuration) -> Unit = { coroutineDelay(it) },
    ): R? = reply(
        timeout.toFiniteJavaDuration("timeout"),
        serializer,
        pollInterval.toFiniteJavaDuration("pollInterval"),
        clock,
        codec,
    ) { delayFn(it.toKotlinDuration()) }
}

/** Null-reply decode rule shared with the D17 signal wait ([SignalCall]): null only for nullable types (D7). */
private fun <R> decodeReplyPayload(
    record: UpdateReplyRecord,
    serializer: KSerializer<R>,
    codec: StepCodec,
): R? {
    val payload = record.replyPayload
    return if (payload != null) {
        codec.decode(payload, serializer)
    } else if (serializer.descriptor.isNullable) {
        null
    } else {
        throw PayloadDecodeException(
            "Update ${record.updateId} was replied with null payload, " +
                "expected non-nullable ${serializer.descriptor.serialName}",
            IllegalStateException("null reply payload for update ${record.updateId}"),
        )
    }
}

/**
 * Optional backend capability for durable updates-with-result (design notes, D19) —
 * the thinnest layer over [SignalJournal]: an update row **is** a signal row (same
 * `PENDING`/`CONSUMED` lifecycle, FIFO per name, same partial-unique dedup index), the
 * reply lives on the D17 wait row, and consumption/wakeup reuse the inherited
 * [resolveOrRegisterWait] / [pollDueSignalWaits] unchanged. Implemented by backends
 * that provision the additive reply/expiry columns on the D17 tables (`PostgresJournal`
 * V7, `SqliteJournal` auto-provisioned, testkit `InMemoryJournal`); the fail-fast
 * posture matches [SideEffectJournal] / [ScheduleJournal] / [SignalJournal] /
 * [QueueJournal] — calling [WorkflowContext.awaitUpdate], [WorkflowContext.replyUpdate],
 * or [Suspendo.sendUpdate] on a journal without this capability fails fast with
 * [UnsupportedOperationException].
 */
public interface UpdateJournal : SignalJournal {

    /**
     * Persists a `PENDING` update for `([workflowId], [updateName])` carrying serialized
     * JSON [payload] (D7/D13), with the D19 contract over the D17 signal storage:
     *
     * - Rejects with [SendUpdateResult.WorkflowAlreadyTerminal] if [workflowId] has a
     *   terminal header (`COMPLETED` or `FAILED`) — the D17 header check; there is no
     *   busy rejection (D19 hard part 2): an update arriving while the run is mid-step
     *   buffers as `PENDING` until the run's next await point, at the honest price of
     *   latency.
     * - When [idempotencyKey] is non-null and already recorded for
     *   `(workflowId, updateName, idempotencyKey)` (whether `PENDING` or consumed),
     *   returns [SendUpdateResult.Duplicate] with the original `updateId` (D19 hard part 3).
     * - Otherwise inserts a new `PENDING` row with monotonic `updateId` and returns
     *   [SendUpdateResult.Accepted].
     * - [expiresAt] bounds how long the update may stay unconsumed (D19 hard part 1):
     *   once the backend clock passes it the row is **terminal** — never consumed by a
     *   later wait, never dropped silently, and it stops waking [SignalPoller] scans.
     *   `null` leaves the update open-ended like a D17 signal.
     */
    @Suppress("LongParameterList") // D19 update-send primitive: workflowId, updateName, payload, optional dedup + expiry
    public suspend fun sendUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String? = null,
        expiresAt: Instant? = null,
    ): SendUpdateResult

    /**
     * Records the workflow's reply for the update consumed at wait `(workflowId,
     * [waitName])` — written onto the D17 wait row (`reply_payload` / `replied_at`),
     * journaled, so every replay returns the same reply per D2. **First reply wins**:
     * a second call (a replayed [WorkflowContext.replyUpdate]) returns
     * [UpdateReplyStatus.ALREADY_REPLIED] and changes nothing. Returns
     * [UpdateReplyStatus.NO_WAIT] when no resolved wait exists at [waitName].
     */
    public suspend fun recordUpdateReply(
        workflowId: WorkflowId,
        waitName: String,
        replyPayload: String?,
    ): UpdateReplyStatus

    /**
     * Read-only lookup backing [UpdateHandle.reply]'s poll: resolves [updateId]
     * through its consumption record to the replying wait and answers with the
     * widened D20 contract [UpdateReplyLookup]:
     *
     * - [UpdateReplyLookup.Replied] once the reply is durable on the replying wait
     *   row ([UpdateReplyLookup.Replied.record] carries the persisted reply).
     * - [UpdateReplyLookup.Awaiting] while the update row exists but carries no
     *   durable reply yet — unconsumed (`PENDING`, including expired-unconsumed,
     *   which stays recorded and terminal) or consumed but not yet answered.
     * - [UpdateReplyLookup.Missing] when no row exists for [updateId] — journal
     *   retention pruned it (D20 "vanished after seen") or the id never belonged
     *   to a persisted update.
     */
    public suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup
}
