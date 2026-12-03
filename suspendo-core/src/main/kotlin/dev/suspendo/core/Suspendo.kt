package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Instant
import kotlin.time.Duration
import kotlinx.coroutines.delay as coroutineDelay

/**
 * Entry point of the M1 engine (design notes, D2).
 *
 * ```
 * Suspendo.workflow(WorkflowId("order-1"), journal) {
 *     val charge = step("charge", retry = Backoff.exponential()) { paymentGateway.charge(order) }
 *     delayUntil("remind", java.time.Duration.ofHours(24))
 *     step("notify") { mailer.send(order.email, "paid: $charge") }
 * }
 * ```
 *
 * Each [workflow] invocation runs the body against the given [Journal].
 * Steps already recorded as completed for this [WorkflowId] are skipped —
 * their recorded payloads are returned without re-running the block — so
 * replaying the same workflow id after a crash resumes from exactly where
 * the run stopped. See [WorkflowContext.step] for the full execution, retry,
 * and step idempotency contract.
 *
 * A body that calls [WorkflowContext.delayUntil] while its timer is pending
 * ends the invocation with a [WorkflowYieldedException] — the caller at the
 * invocation boundary (worker loop, test) lets the run go and leaves the
 * wake-up to the [TimerPoller].
 */
public object Suspendo {
    public const val VERSION: String = "0.0.1-SNAPSHOT"

    /**
     * Runs one workflow invocation: creates a fresh [WorkflowContext] (fresh
     * per-invocation name registries) and executes [block]. Never blocks —
     * everything is `suspend` on top of the [Journal] protocol (D1).
     *
     * The [clock] is the engine's time source — durable sleeps
     * ([WorkflowContext.delayUntil]) read it. Production wiring passes
     * [Clock.system] (the default); tests pass a virtual clock such as the
     * suspendo-test `VirtualClock`.
     *
     * [delay] is invoked between retry attempts (defaults to
     * `kotlinx.coroutines.delay`); tests inject a virtual-time functor so retry
     * suites never sleep for real (design notes, D8).
     */
    // LongParameterList: clock and delay are injectable runtime seams for
    // virtual-time tests; both have production defaults so callers omit them.
    @Suppress("LongParameterList")
    public suspend fun <T> workflow(
        workflowId: WorkflowId,
        journal: Journal,
        clock: Clock = Clock.system,
        delay: suspend (Duration) -> Unit = { coroutineDelay(it) },
        block: suspend WorkflowContext.() -> T,
    ): T = WorkflowContext(workflowId, journal, clock, delay).block()

    /**
     * Reconciles code-declared schedule [specs] against [journal] at startup (design notes, D16).
     *
     * Code is the source of truth by [ScheduleSpec.id]: missing schedules are created as
     * [ScheduleStatus.ACTIVE] with their first due time evaluated against [clock]; unchanged
     * specs keep their persisted state (`nextDueAt`, `status`, `lastFiredAt`,
     * `activeWorkflowId`); changed specs update in place and recompute `nextDueAt` when
     * trigger or zone changed. Schedules absent from [specs] are deliberately **not**
     * deleted so rolling deploys never drop another replica's schedules — use
     * [ScheduleJournal.deleteSchedule] for explicit removal.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [ScheduleJournal], and with [IllegalArgumentException] if [specs] contains duplicate ids.
     */
    public suspend fun applySchedules(
        journal: Journal,
        specs: List<ScheduleSpec>,
        clock: Clock = Clock.system,
    ): List<ScheduleRecord> {
        val scheduleJournal = journal as? ScheduleJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement ScheduleJournal",
            )
        val seen = HashSet<ScheduleId>(specs.size)
        for (spec in specs) {
            require(seen.add(spec.id)) { "duplicate schedule id in applySchedules: ${spec.id}" }
        }
        val now = clock.now()
        return specs.map { spec -> scheduleJournal.upsertSchedule(spec, now) }
    }

    /**
     * Claims all unclaimed historical ticks of [scheduleId] inside the bounded inclusive
     * window `[from, to]` (design notes, D16).
     *
     * Each tick registers its deterministic `schedule:<id>:<epochSecond>` workflow header;
     * ticks already started, completed, or failed in [journal] are skipped by the workflow-id
     * uniqueness guard. Rejects inverted windows or windows exceeding [bounds] before writing
     * any rows. Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [ScheduleJournal], and with [IllegalArgumentException] if [scheduleId] is unknown or the
     * window violates [bounds].
     */
    // LongParameterList: bounds carries a safe default so callers omit it for standard windows.
    @Suppress("LongParameterList")
    public suspend fun backfillSchedule(
        journal: Journal,
        scheduleId: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds = BackfillBounds.DEFAULT,
    ): List<ClaimedSchedule> {
        val scheduleJournal = journal as? ScheduleJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement ScheduleJournal",
            )
        return scheduleJournal.backfillSchedule(scheduleId, from, to, bounds)
    }

    /**
     * Atomically claims the next due tick of [scheduleId] immediately at [clock] without
     * waiting for `nextDueAt` to elapse (design notes, D16), respecting [OverlapPolicy].
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [ScheduleJournal].
     */
    public suspend fun triggerSchedule(
        journal: Journal,
        scheduleId: ScheduleId,
        clock: Clock = Clock.system,
    ): TriggerScheduleResult {
        val scheduleJournal = journal as? ScheduleJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement ScheduleJournal",
            )
        return scheduleJournal.triggerSchedule(scheduleId, clock.now())
    }

    /**
     * Sends an asynchronous external signal to [workflowId] under [signalName] carrying
     * [payload] serialized via [codec] (design notes, D7 + D17).
     *
     * - Early signals (arriving before any matching `awaitSignal` wait) persist as
     *   [SignalStatus.PENDING] and are consumed FIFO when the run reaches its wait.
     * - Supplying [idempotencyKey] deduplicates retries for the same
     *   `(workflowId, signalName, idempotencyKey)` across both `PENDING` and `CONSUMED`
     *   signals ([SendSignalResult.Duplicate]).
     * - Sends targeting a workflow whose run-header in `suspendo_workflows` is already
     *   terminal (`COMPLETED` or `FAILED`) are rejected with
     *   [SendSignalResult.WorkflowAlreadyTerminal] without inserting an orphaned row;
     *   headerless or `RUNNING` workflows remain signalable.
     * - Fails fast with [UnsupportedOperationException] if [journal] does not implement
     *   [SignalJournal].
     */
    // LongParameterList: idempotencyKey and codec are optional D17/D7 producer knobs with sensible defaults.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> sendSignal(
        journal: Journal,
        workflowId: WorkflowId,
        signalName: String,
        payload: T?,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
    ): SendSignalResult = sendSignal(
        journal = journal,
        workflowId = workflowId,
        signalName = signalName,
        payload = payload,
        serializer = serializer(),
        idempotencyKey = idempotencyKey,
        codec = codec,
    )

    /**
     * Explicit-serializer overload of [sendSignal] (design notes, D7 + D17) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus optional idempotencyKey and codec knobs.
    @Suppress("LongParameterList")
    public suspend fun <T> sendSignal(
        journal: Journal,
        workflowId: WorkflowId,
        signalName: String,
        payload: T?,
        serializer: KSerializer<T>,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
    ): SendSignalResult {
        require(signalName.isNotBlank()) { "signalName must not be blank" }
        require(idempotencyKey == null || idempotencyKey.isNotBlank()) {
            "idempotencyKey must not be blank when provided"
        }
        val signalJournal = journal as? SignalJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement SignalJournal",
            )
        val encoded = codec.encode(payload, serializer)
        return signalJournal.sendSignal(workflowId, signalName, encoded, idempotencyKey)
    }

    /**
     * Enqueues a durable work item onto [queueName] carrying [payload] serialized via [codec]
     * (design notes, D7 + D18).
     *
     * Persists the item as [QueueItemStatus.PENDING] regardless of current queue depth
     * (backpressure is enforced at dispatch by [QueuePoller]). Supplying [deduplicationKey]
     * deduplicates retries for the same `(queueName, deduplicationKey)` and returns
     * [EnqueueResult.Duplicate] carrying the existing item's identifiers.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [QueueJournal].
     */
    // LongParameterList: deduplicationKey and codec are optional D18/D7 producer knobs with sensible defaults.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> enqueue(
        journal: Journal,
        queueName: String,
        payload: T?,
        deduplicationKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
    ): EnqueueResult = enqueue(
        journal = journal,
        queueName = queueName,
        payload = payload,
        serializer = serializer(),
        deduplicationKey = deduplicationKey,
        codec = codec,
    )

    /**
     * Explicit-serializer overload of [enqueue] (design notes, D7 + D18) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus optional deduplicationKey and codec knobs.
    @Suppress("LongParameterList")
    public suspend fun <T> enqueue(
        journal: Journal,
        queueName: String,
        payload: T?,
        serializer: KSerializer<T>,
        deduplicationKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
    ): EnqueueResult {
        require(queueName.isNotBlank()) { "queueName must not be blank" }
        require(deduplicationKey == null || deduplicationKey.isNotBlank()) {
            "deduplicationKey must not be blank when provided"
        }
        val queueJournal = journal as? QueueJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement QueueJournal",
            )
        val encoded = codec.encode(payload, serializer)
        return queueJournal.enqueue(queueName, encoded, deduplicationKey)
    }
}
