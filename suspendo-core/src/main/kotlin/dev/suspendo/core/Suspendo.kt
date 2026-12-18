package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import java.util.Properties
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toKotlinDuration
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
// TooManyFunctions/LargeClass: the object is the library's single entry point (D1) —
// enqueueAndAwait/enqueueAndAwaitOrNull (issue #108) extend the queue surface,
// splitting them off would fragment the API the docs point at.
@Suppress("TooManyFunctions", "LargeClass")
public object Suspendo {
    /**
     * Library version, generated from the Gradle build (issue #209): the root
     * `build.gradle.kts` writes the project version into a
     * `dev/suspendo/version.properties` resource in every published module
     * (`writeVersionProperties` task, packed by `processResources`) and this
     * reads it from the classpath at first access. There is no version
     * constant in the sources to go stale — releases bump only the build
     * file. When the resource is absent (bare-jar / classloader edge cases)
     * or unreadable, the value falls back to `"unknown"` — never throws.
     */
    public val VERSION: String = readVersion()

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
     *
     * [schemaMismatchPolicy] is the replay-time compatibility knob (design
     * notes, D10 v2; issue #268): when a replayed step's journaled schema
     * hash (issue #267) and the hash the current code computes are both
     * non-null and differ, the engine reacts before decoding the recorded
     * payload. [SchemaMismatchPolicy.WARN_AND_CONTINUE] (the default) logs a
     * structured warning and continues; [SchemaMismatchPolicy.FAIL_FAST]
     * throws [StepSchemaMismatchException] before the codec runs;
     * [SchemaMismatchPolicy.IGNORE] proceeds silently. Workers replaying
     * through this entry point inherit the policy they were wired with.
     *
     * [onSchemaMismatch] fires once per detected mismatch before the policy
     * reacts (under FAIL_FAST and IGNORE too), carrying the
     * [SchemaMismatchEvent] — the seam the `suspendo.step.schema.mismatch`
     * Micrometer counter binds to (suspendo-micrometer); the engine itself
     * carries no metrics dependency.
     *
     * [onStepCompleted] fires once per **first-run** step completion, after
     * the `Completed` outcome is journaled, carrying the [StepCompletedEvent]
     * (workflow id, step name, duration measured on the injected [clock],
     * completing attempt) — the seam the `suspendo.step.duration` Micrometer
     * timer binds to (issue #288). Replays return recorded payloads before
     * the execution loop, so they never re-fire the hook; a failed step never
     * fires it (a failure event is a named follow-up).
     */
    // LongParameterList: clock, delay, schemaMismatchPolicy, onSchemaMismatch,
    // and onStepCompleted are injectable runtime seams for virtual-time tests
    // and metrics wiring; all have production defaults so callers omit them.
    @Suppress("LongParameterList")
    public suspend fun <T> workflow(
        workflowId: WorkflowId,
        journal: Journal,
        clock: Clock = Clock.system,
        delay: suspend (KotlinDuration) -> Unit = { coroutineDelay(it) },
        schemaMismatchPolicy: SchemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
        onSchemaMismatch: (SchemaMismatchEvent) -> Unit = {},
        onStepCompleted: (StepCompletedEvent) -> Unit = {},
        block: suspend WorkflowContext.() -> T,
    ): T = WorkflowContext(workflowId, journal, clock, delay, schemaMismatchPolicy, onSchemaMismatch, onStepCompleted).block()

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
     * Sends an update-with-result to [workflowId] under [updateName] carrying [payload]
     * serialized via [codec] (design notes, D7 + D19) — the question channel the
     * fire-and-forget [sendSignal] lacks. The returned [SendUpdateResult] carries an
     * [UpdateHandle] whose `reply(timeout)` polls the durable reply the workflow writes
     * via [WorkflowContext.replyUpdate] (the DBOS `get_event` pattern — a plain poll,
     * never a caller-side yield).
     *
     * - Early updates (arriving before the run reaches its `awaitUpdate`) persist as
     *   `PENDING`, bounded by [expiresAt]: once the backend clock passes it the update is
     *   terminal — never consumed by a later wait, never dropped silently; a `null`
     *   [expiresAt] leaves it open-ended like a D17 signal (D19 hard part 1).
     * - There is no busy rejection (D19 hard part 2): an update sent while the run is
     *   mid-step buffers until the run's next await point — the honest price is latency,
     *   an answer arrives only when the run next awaits. Rejection happens only against
     *   terminal run headers ([SendUpdateResult.WorkflowAlreadyTerminal], the D17 check).
     * - Supplying [idempotencyKey] deduplicates retries for the same
     *   `(workflowId, updateName, idempotencyKey)` across `PENDING` and consumed updates
     *   ([SendUpdateResult.Duplicate] carries the original id; both callers read the same
     *   journaled reply, D19 hard part 3).
     * - Fails fast with [UnsupportedOperationException] if [journal] does not implement
     *   [UpdateJournal].
     *
     * Structural exclusions (documented on [UpdateHandle]): never call
     * [UpdateHandle.reply] inside a workflow body (replay-nondeterministic, D1/D2);
     * workflow-to-workflow request/response composes from two signals instead.
     */
    // LongParameterList: idempotencyKey, codec, and expiresAt are optional D19/D7 producer
    // knobs with sensible defaults; callers use named arguments (same rationale as sendSignal).
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> sendUpdate(
        journal: Journal,
        workflowId: WorkflowId,
        updateName: String,
        payload: T?,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
        expiresAt: Instant? = null,
    ): SendUpdateResult = sendUpdate(
        journal = journal,
        workflowId = workflowId,
        updateName = updateName,
        payload = payload,
        serializer = serializer(),
        idempotencyKey = idempotencyKey,
        codec = codec,
        expiresAt = expiresAt,
    )

    /**
     * Explicit-serializer overload of [sendUpdate] (design notes, D7 + D19) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus the optional idempotencyKey, codec, and
    // expiresAt producer knobs.
    @Suppress("LongParameterList")
    public suspend fun <T> sendUpdate(
        journal: Journal,
        workflowId: WorkflowId,
        updateName: String,
        payload: T?,
        serializer: KSerializer<T>,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
        expiresAt: Instant? = null,
    ): SendUpdateResult {
        require(updateName.isNotBlank()) { "updateName must not be blank" }
        require(idempotencyKey == null || idempotencyKey.isNotBlank()) {
            "idempotencyKey must not be blank when provided"
        }
        val updateJournal = journal as? UpdateJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement UpdateJournal",
            )
        val encoded = codec.encode(payload, serializer)
        return updateJournal.sendUpdate(workflowId, updateName, encoded, idempotencyKey, expiresAt)
    }

    /**
     * Update-with-start (design notes, D24 part 2): the same parameter list as
     * [sendUpdate] plus the workflow **body** carried at the call site, answering one of
     * the four [SendUpdateWithStartResult] outcomes decided by the target's header state
     * in one journal transaction ([UpdateJournal.sendUpdateWithStart]):
     *
     * - **No header** → `Started` — the run header was claimed and the update inserted
     *   `PENDING` in one transaction, and **the caller's process runs [block]** as a
     *   plain [workflow] call: the caller is the first worker (the `enqueueAndAwait`
     *   caller-side posture; D1's no-registry rule means the poller cannot consult any
     *   registry, so the start arm must carry the body). Because the just-inserted row
     *   is the earliest `PENDING` candidate at [updateName], the body's first
     *   `awaitUpdate` consumes it **synchronously in-process** — no poller round trip.
     *   A body that later reaches an unresolved wait ends this call with a
     *   [WorkflowYieldedException] like every worker invocation — nothing parks here.
     * - **Header `RUNNING`** → `Buffered` — the update buffers exactly as [sendUpdate]
     *   and the local body never runs; a racing second start reduces to this arm, so
     *   two racing starts cannot double-run the body.
     * - **Duplicate [idempotencyKey]** (once a header exists) → `Duplicate` — a retry
     *   after a crash cannot double-start.
     * - **Header terminal** → [SendUpdateWithStartResult.WorkflowAlreadyTerminal] — the
     *   D17 rejection; reopen stays an operator act (`AdminWriteOps.retry`).
     *
     * The result is returned after the start arm's body finishes or yields; the
     * `Started.handle` polls the durable reply the body (or a later wake) writes via
     * [WorkflowContext.replyUpdate]. Fails fast with
     * [UnsupportedOperationException] if [journal] does not implement [UpdateJournal].
     *
     * Structural exclusions (documented on [UpdateHandle]): never call this inside a
     * workflow body — the carried body is a workflow invocation and the caller-side
     * entry re-enters the journal outside any run (D1/D2).
     */
    // LongParameterList: sendUpdate's producer knobs plus the carried body — the D24
    // signature; callers use named arguments (same rationale as sendUpdate).
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> sendUpdateWithStart(
        journal: Journal,
        workflowId: WorkflowId,
        updateName: String,
        payload: T?,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
        expiresAt: Instant? = null,
        noinline block: suspend WorkflowContext.() -> Unit,
    ): SendUpdateWithStartResult = sendUpdateWithStart(
        journal = journal,
        workflowId = workflowId,
        updateName = updateName,
        payload = payload,
        serializer = serializer(),
        idempotencyKey = idempotencyKey,
        codec = codec,
        expiresAt = expiresAt,
        block = block,
    )

    /**
     * Explicit-serializer overload of [sendUpdateWithStart] (design notes, D7 + D24) for
     * callers holding a [KSerializer] directly; the carried [block] semantics are the
     * reified overload's.
     */
    // LongParameterList: explicit serializer plus the D24 producer knobs and the body.
    @Suppress("LongParameterList")
    public suspend fun <T> sendUpdateWithStart(
        journal: Journal,
        workflowId: WorkflowId,
        updateName: String,
        payload: T?,
        serializer: KSerializer<T>,
        idempotencyKey: String? = null,
        codec: StepCodec = JsonStepCodec(),
        expiresAt: Instant? = null,
        block: suspend WorkflowContext.() -> Unit,
    ): SendUpdateWithStartResult {
        require(updateName.isNotBlank()) { "updateName must not be blank" }
        require(idempotencyKey == null || idempotencyKey.isNotBlank()) {
            "idempotencyKey must not be blank when provided"
        }
        val updateJournal = journal as? UpdateJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement UpdateJournal",
            )
        val encoded = codec.encode(payload, serializer)
        val outcome = updateJournal.sendUpdateWithStart(workflowId, updateName, encoded, idempotencyKey, expiresAt)
        // The start arm's body runs in the caller's process (D1: there is no registry a
        // poller could consult) — this caller is the run's first worker. The just-inserted
        // PENDING row is the earliest candidate at the name, so the body's first
        // awaitUpdate consumes it synchronously in-process. A yielding body surfaces its
        // WorkflowYieldedException here, after the start transaction committed.
        if (outcome is SendUpdateWithStartResult.Started) {
            workflow(workflowId, journal) { block() }
        }
        return outcome
    }

    /**
     * Enqueues a durable work item onto [queueName] carrying [payload] serialized via [codec]
     * (design notes, D7 + D18).
     *
     * Persists the item as [QueueItemStatus.PENDING] regardless of current queue depth
     * (backpressure is enforced at dispatch by [QueuePoller]) unless [maxDepth] is given
     * and the queue's PENDING count has reached it — then the enqueue is refused with
     * [EnqueueResult.Refused] and nothing is persisted (design notes, D22; issue #167).
     * Supplying [deduplicationKey] deduplicates retries for the same
     * `(queueName, deduplicationKey)` and returns [EnqueueResult.Duplicate] carrying the
     * existing item's identifiers; duplicate detection wins over the depth gate, since
     * the awaited work already sits in the queue. [priority] (any `Int`, higher wins)
     * orders dispatch ahead of lower-priority items.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [QueueJournal]; with [IllegalArgumentException] when [maxDepth] is non-positive.
     */
    // LongParameterList: deduplicationKey, priority, and codec are optional D18/D22/D7 producer knobs with sensible defaults.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> enqueue(
        journal: Journal,
        queueName: String,
        payload: T?,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
    ): EnqueueResult = enqueue(
        journal = journal,
        queueName = queueName,
        payload = payload,
        serializer = serializer(),
        deduplicationKey = deduplicationKey,
        priority = priority,
        maxDepth = maxDepth,
        codec = codec,
    )

    /**
     * Explicit-serializer overload of [enqueue] (design notes, D7 + D18) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus optional deduplicationKey, priority, maxDepth, and codec knobs.
    @Suppress("LongParameterList")
    public suspend fun <T> enqueue(
        journal: Journal,
        queueName: String,
        payload: T?,
        serializer: KSerializer<T>,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
    ): EnqueueResult {
        require(queueName.isNotBlank()) { "queueName must not be blank" }
        require(deduplicationKey == null || deduplicationKey.isNotBlank()) {
            "deduplicationKey must not be blank when provided"
        }
        require(maxDepth == null || maxDepth > 0) { "maxDepth must be positive when given, got $maxDepth" }
        val queueJournal = journal as? QueueJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement QueueJournal",
            )
        val encoded = codec.encode(payload, serializer)
        return queueJournal.enqueue(queueName, encoded, deduplicationKey, priority, maxDepth)
    }

    /**
     * Enqueues a durable work item onto [queueName] (exactly [enqueue]'s dedup semantics)
     * and suspends **the caller** until that item's consumer workflow reaches a terminal
     * queue-item state, returning the consumer's journaled result payload (design notes,
     * D18; issue #108).
     *
     * # Mechanism — caller-side polling, not the D17 yield machinery
     *
     * The wait polls [QueueJournal.getQueueItem] every [pollInterval] (default
     * `500 ms`) until the item row leaves `PENDING`/`RUNNING`. This is deliberately
     * **not** the D17 `awaitSignal` mechanism: `awaitSignal` suspends a *workflow
     * invocation* — it ends the run with a [WorkflowYieldedException] and the journaled
     * wait is consumed by a replay after [SignalPoller] wakes the run. The
     * `enqueueAndAwait` caller is ordinary application code (an HTTP handler, a test, a
     * parent process) with no journal to replay, so the honest mechanism is a plain
     * poll on the item row. For the same reason this function must **never be called
     * inside a workflow body**: a poll is not journaled, so a crash-replayed workflow
     * would re-poll non-deterministically (D1/D2). Workflow-to-queue waits compose the
     * other way round — enqueue inside the workflow, observe the outcome via a step
     * or [WorkflowContext.awaitSignal].
     *
     * # Outcomes
     *
     * - `COMPLETED` — the result payload is read from the consumer's journaled result
     *   step and decoded with [codec] (D7). A queue consumer handler returns `Unit`
     *   today, so handlers that want to expose a result journal it via a durable step —
     *   `step([resultStepName]) { ... }` — and this function reads that step's
     *   `Completed` payload; pass `R = Unit` and leave [resultStepName] `null` when the
     *   consumer exposes no result (the successful return value is then `Unit`). A
     *   result step that completed without a payload decodes to `null`; a result step
     *   that is missing or not `Completed` when the item turns `COMPLETED` is a
     *   consumer/configuration drift and fails fast with [IllegalStateException]
     *   (the item is already `COMPLETED` at that point, so the step — if the handler
     *   ran it — is always journalled first).
     * - `FAILED` / `DEAD` — [QueueItemFailedException] (typed terminal failure: the
     *   consumer failed with no failure policy, or past its [QueueSpec.maxFailures]
     *   cap). The failure policy itself lives in [QueuePoller] (issue #106): a retried
     *   item simply stays `PENDING` and the wait keeps polling until it eventually
     *   completes or dead-letters.
     *
     * Supplying [deduplicationKey] composes: a [EnqueueResult.Duplicate] result awaits
     * the *existing* item, so concurrent producers asking for the same work all await
     * — and get — one outcome.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [QueueJournal].
     */
    // LongParameterList: resultStepName, deduplicationKey, priority, maxDepth, codec,
    // pollInterval, and clock are independent D18/D22/D7 producer knobs with production
    // defaults; callers use named arguments (same rationale as Suspendo.enqueue).
    @Suppress("LongParameterList")
    public suspend inline fun <reified P, reified R> enqueueAndAwait(
        journal: Journal,
        queueName: String,
        payload: P?,
        resultStepName: String? = null,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: Duration = Duration.ofMillis(DEFAULT_AWAIT_POLL_INTERVAL_MILLIS),
        clock: Clock = Clock.system,
    ): R? {
        require(resultStepName != null || R::class == Unit::class) {
            "enqueueAndAwait without resultStepName can only declare R = Unit, got ${R::class.qualifiedName}; " +
                "pass resultStepName to decode the consumer's journaled result step"
        }
        return enqueueAndAwait(
            journal = journal,
            queueName = queueName,
            payload = payload,
            serializer = serializer(),
            resultStepName = resultStepName,
            resultSerializer = serializer(),
            deduplicationKey = deduplicationKey,
            priority = priority,
            maxDepth = maxDepth,
            codec = codec,
            pollInterval = pollInterval,
            clock = clock,
            delay = { coroutineDelay(it.toKotlinDuration()) },
        )
    }

    /**
     * [enqueueAndAwait] with [pollInterval] in `kotlin.time.Duration` (design notes, D23).
     * [pollInterval] is **required** here: defaulted, it would leave a call that omits it
     * ambiguous between the two overloads. Converts and delegates to the `java.time`
     * original; a non-finite [pollInterval] fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend inline fun <reified P, reified R> enqueueAndAwait(
        journal: Journal,
        queueName: String,
        payload: P?,
        resultStepName: String? = null,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: KotlinDuration,
        clock: Clock = Clock.system,
    ): R? = enqueueAndAwait(
        journal, queueName, payload, resultStepName, deduplicationKey, priority, maxDepth, codec,
        pollInterval.toFiniteJavaDuration("pollInterval"), clock,
    )

    /**
     * Explicit-serializer overload of [enqueueAndAwait] (design notes, D7 + D18) for
     * callers holding a [KSerializer] directly, and the seam virtual-time tests use:
     * the injectable [delay] functor paces the poll loop the same way
     * [Suspendo.workflow]'s retry delay does (D8) — the production default is
     * `kotlinx.coroutines.delay`.
     */
    // LongParameterList: explicit serializer plus the independent D18/D22/D7 producer knobs.
    @Suppress("LongParameterList")
    public suspend fun <P, R> enqueueAndAwait(
        journal: Journal,
        queueName: String,
        payload: P?,
        serializer: KSerializer<P>,
        resultStepName: String? = null,
        resultSerializer: KSerializer<R>,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: Duration = Duration.ofMillis(DEFAULT_AWAIT_POLL_INTERVAL_MILLIS),
        clock: Clock = Clock.system,
        delay: suspend (Duration) -> Unit = { coroutineDelay(it.toKotlinDuration()) },
    ): R? {
        // The await knobs are validated before the enqueue side effect (issue #243
        // finding 5): an invalid call must not persist an item row it then abandons.
        validatedQueueJournal(journal)
        validateAwaitArgs(queueName, resultStepName, pollInterval, timeout = null)
        return awaitEnqueuedQueueItem(
            journal = journal,
            enqueued = enqueue(journal, queueName, payload, serializer, deduplicationKey, priority, maxDepth, codec),
            queueName = queueName,
            resultStepName = resultStepName,
            resultSerializer = resultSerializer,
            codec = codec,
            pollInterval = pollInterval,
            timeout = null,
            clock = clock,
            delayFn = delay,
        )
    }

    /**
     * Explicit-serializer [enqueueAndAwait] with [pollInterval] in `kotlin.time.Duration`
     * (design notes, D23): the reified twin's contract, with the required [pollInterval],
     * and its virtual-time seam — the injected [delay] functor is paced in
     * `kotlin.time.Duration` too. Converts and delegates to the `java.time` original.
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend fun <P, R> enqueueAndAwait(
        journal: Journal,
        queueName: String,
        payload: P?,
        serializer: KSerializer<P>,
        resultStepName: String? = null,
        resultSerializer: KSerializer<R>,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: KotlinDuration,
        clock: Clock = Clock.system,
        delay: suspend (KotlinDuration) -> Unit = { coroutineDelay(it) },
    ): R? = enqueueAndAwait(
        journal, queueName, payload, serializer, resultStepName, resultSerializer, deduplicationKey,
        priority, maxDepth, codec, pollInterval.toFiniteJavaDuration("pollInterval"), clock,
    ) { delay(it.toKotlinDuration()) }

    /**
     * Bounded variant of [enqueueAndAwait] (design notes, D18; the `awaitSignalOrNull`
     * convention, D17): identical semantics, but returns `null` when the
     * injected [clock] has passed `clock.now() + [timeout]` without the item reaching
     * a terminal state — and only then. `FAILED` / `DEAD` items still surface as
     * [QueueItemFailedException]; `null` is reserved for "no answer in time". The
     * deadline is measured on the injected [clock] (never wall time), so a testkit
     * `VirtualClock` drives timeouts without real sleeps.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [QueueJournal].
     */
    // LongParameterList: same independent producer knobs as enqueueAndAwait plus timeout.
    @Suppress("LongParameterList")
    public suspend inline fun <reified P, reified R> enqueueAndAwaitOrNull(
        journal: Journal,
        queueName: String,
        payload: P?,
        timeout: Duration,
        resultStepName: String? = null,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: Duration = Duration.ofMillis(DEFAULT_AWAIT_POLL_INTERVAL_MILLIS),
        clock: Clock = Clock.system,
    ): R? {
        require(resultStepName != null || R::class == Unit::class) {
            "enqueueAndAwaitOrNull without resultStepName can only declare R = Unit, got ${R::class.qualifiedName}; " +
                "pass resultStepName to decode the consumer's journaled result step"
        }
        return enqueueAndAwaitOrNull(
            journal = journal,
            queueName = queueName,
            payload = payload,
            timeout = timeout,
            serializer = serializer(),
            resultStepName = resultStepName,
            resultSerializer = serializer(),
            deduplicationKey = deduplicationKey,
            priority = priority,
            maxDepth = maxDepth,
            codec = codec,
            pollInterval = pollInterval,
            clock = clock,
            delay = { coroutineDelay(it.toKotlinDuration()) },
        )
    }

    /**
     * [enqueueAndAwaitOrNull] with [timeout] and [pollInterval] in `kotlin.time.Duration`
     * (design notes, D23). The required [timeout] already selects this overload, so
     * [pollInterval] keeps its default. Converts and delegates to the `java.time`
     * original; a non-finite [timeout] or [pollInterval] fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend inline fun <reified P, reified R> enqueueAndAwaitOrNull(
        journal: Journal,
        queueName: String,
        payload: P?,
        timeout: KotlinDuration,
        resultStepName: String? = null,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: KotlinDuration = DEFAULT_AWAIT_POLL_INTERVAL_MILLIS.milliseconds,
        clock: Clock = Clock.system,
    ): R? = enqueueAndAwaitOrNull(
        journal, queueName, payload, timeout.toFiniteJavaDuration("timeout"), resultStepName, deduplicationKey,
        priority, maxDepth, codec, pollInterval.toFiniteJavaDuration("pollInterval"), clock,
    )

    /**
     * Explicit-serializer overload of [enqueueAndAwaitOrNull] (design notes, D7 + D18)
     * for callers holding a [KSerializer] directly, with the injectable [delay] pacing
     * seam documented there.
     */
    // LongParameterList: explicit serializer plus timeout and the independent producer knobs.
    @Suppress("LongParameterList")
    public suspend fun <P, R> enqueueAndAwaitOrNull(
        journal: Journal,
        queueName: String,
        payload: P?,
        timeout: Duration,
        serializer: KSerializer<P>,
        resultStepName: String? = null,
        resultSerializer: KSerializer<R>,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: Duration = Duration.ofMillis(DEFAULT_AWAIT_POLL_INTERVAL_MILLIS),
        clock: Clock = Clock.system,
        delay: suspend (Duration) -> Unit = { coroutineDelay(it.toKotlinDuration()) },
    ): R? {
        // Same pre-enqueue validation as [enqueueAndAwait] (issue #243 finding 5).
        validatedQueueJournal(journal)
        validateAwaitArgs(queueName, resultStepName, pollInterval, timeout)
        return awaitEnqueuedQueueItem(
            journal = journal,
            enqueued = enqueue(journal, queueName, payload, serializer, deduplicationKey, priority, maxDepth, codec),
            queueName = queueName,
            resultStepName = resultStepName,
            resultSerializer = resultSerializer,
            codec = codec,
            pollInterval = pollInterval,
            timeout = timeout,
            clock = clock,
            delayFn = delay,
        )
    }

    /**
     * Explicit-serializer [enqueueAndAwaitOrNull] with [timeout] and [pollInterval] in
     * `kotlin.time.Duration` (design notes, D23): the reified twin's contract, and its
     * virtual-time seam — the injected [delay] functor is paced in `kotlin.time.Duration`
     * too. Converts and delegates to the `java.time` original.
     */
    @Suppress("LongParameterList") // the twin repeats the original's parameter list one-to-one
    public suspend fun <P, R> enqueueAndAwaitOrNull(
        journal: Journal,
        queueName: String,
        payload: P?,
        timeout: KotlinDuration,
        serializer: KSerializer<P>,
        resultStepName: String? = null,
        resultSerializer: KSerializer<R>,
        deduplicationKey: String? = null,
        priority: Int = 0,
        maxDepth: Long? = null,
        codec: StepCodec = JsonStepCodec(),
        pollInterval: KotlinDuration = DEFAULT_AWAIT_POLL_INTERVAL_MILLIS.milliseconds,
        clock: Clock = Clock.system,
        delay: suspend (KotlinDuration) -> Unit = { coroutineDelay(it) },
    ): R? = enqueueAndAwaitOrNull(
        journal, queueName, payload, timeout.toFiniteJavaDuration("timeout"), serializer, resultStepName,
        resultSerializer, deduplicationKey, priority, maxDepth, codec,
        pollInterval.toFiniteJavaDuration("pollInterval"), clock,
    ) { delay(it.toKotlinDuration()) }

    /**
     * Deletes at most [batchSize] prunable terminal-run history from [journal]
     * (design notes, D20) — the user entry point for the opt-in
     * [RetentionOps] capability. Every count in the returned [PruneResult] is
     * rows actually deleted; repeat calls until [PruneResult.prunedRuns] is
     * below [batchSize] to drain. The cutoff is judged by the backend's own
     * clock (Postgres `now()` / the embedded journal's `Clock`) — [retention]
     * is a [Duration], never an application-computed instant.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not
     * implement [RetentionOps]; with [IllegalArgumentException] on a negative
     * [retention] or a non-positive [batchSize].
     */
    public suspend fun prune(
        journal: Journal,
        retention: Duration,
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
    ): PruneResult {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        require(batchSize > 0) { "batchSize must be positive, got $batchSize" }
        return retentionJournal(journal).prune(retention, batchSize)
    }

    /**
     * [prune] with [retention] in `kotlin.time.Duration` (design notes, D23): converts and
     * delegates to the `java.time` original. A non-finite [retention]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public suspend fun prune(
        journal: Journal,
        retention: KotlinDuration,
        batchSize: Int = DEFAULT_PRUNE_BATCH_SIZE,
    ): PruneResult = prune(journal, retention.toFiniteJavaDuration("retention"), batchSize)

    /**
     * Returns the number of prunable terminal runs in [journal] right now —
     * the cheap dry run behind [prune] (design notes, D20). Fails fast with
     * [UnsupportedOperationException] if [journal] does not implement
     * [RetentionOps].
     */
    public suspend fun countPrunable(journal: Journal, retention: Duration): Int {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        return retentionJournal(journal).countPrunable(retention)
    }

    /**
     * [countPrunable] with [retention] in `kotlin.time.Duration` (design notes, D23): the
     * same twin as [prune] above — converts and delegates to the `java.time` original, and
     * refuses a non-finite [retention] exactly as it does.
     */
    public suspend fun countPrunable(journal: Journal, retention: KotlinDuration): Int =
        countPrunable(journal, retention.toFiniteJavaDuration("retention"))

    /** Fail-fast [UnsupportedOperationException] when the backend lacks the [RetentionOps] capability. */
    private fun retentionJournal(journal: Journal): RetentionOps =
        journal as? RetentionOps
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement RetentionOps",
            )

    /**
     * Plain single-read poll of the latest outbound event a workflow published under
     * [eventName] (design notes, D21) — the caller side of [WorkflowContext.publishEvent].
     * One journal read ([EventJournal.pollLatestEvent]), answered immediately: `null`
     * when the name was never published **or** nothing newer than [after] exists —
     * no wait, no paced loop, no yield, no `OrNull` variant (a poll that finds
     * nothing answers `null` immediately; the D18/D19 poll-not-yield posture carried
     * one step further — a single read, not a loop).
     *
     * [after] is the change-detection bookmark ("does a later [WorkflowContext.publishEvent]
     * to the same name exist?"): pass the [WorkflowEvent.publishedAt] you last observed;
     * timestamps are written by the backend clock only, so the bookmark filters reads.
     * The record's JSON payload is decoded via [codec] (D7) into [T]; a `null` payload
     * decodes only into nullable types — otherwise [PayloadDecodeException] (the
     * [UpdateHandle.reply] decode rule). `null` cannot distinguish "never published"
     * from "pruned with its run" (D21 hard part 1) — it honestly means "nothing readable".
     *
     * **Never call [pollEvent] inside a workflow body**: a poll is not journaled, so a
     * crash-replayed workflow would re-poll non-deterministically (D1/D2) — the same
     * exclusion [UpdateHandle.reply] and `enqueueAndAwait` document. Cross-workflow
     * reads compose from two signals or stay outside runs.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not implement
     * [EventJournal], and with [IllegalArgumentException] if [eventName] is blank.
     */
    // LongParameterList: journal, workflow handle, event name, serializer, codec, and
    // bookmark are the independent D21/D7 poll knobs with production defaults (same
    // rationale as enqueueAndAwait).
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> pollEvent(
        journal: Journal,
        workflowId: WorkflowId,
        eventName: String,
        codec: StepCodec = JsonStepCodec(),
        after: Instant? = null,
    ): WorkflowEvent<T>? = pollEvent(journal, workflowId, eventName, serializer<T>(), codec, after)

    /**
     * Explicit-serializer overload of [pollEvent] (design notes, D7) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: mirrors the reified overload's independent knobs one-to-one.
    @Suppress("LongParameterList")
    public suspend fun <T> pollEvent(
        journal: Journal,
        workflowId: WorkflowId,
        eventName: String,
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
        after: Instant? = null,
    ): WorkflowEvent<T>? {
        require(eventName.isNotBlank()) { "eventName must not be blank" }
        val eventJournal = journal as? EventJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement EventJournal",
            )
        val record = eventJournal.pollLatestEvent(workflowId, eventName, after) ?: return null
        return WorkflowEvent(
            workflowId = record.workflowId,
            eventName = record.eventName,
            payload = decodeEventPayload(record, serializer, codec),
            publishedAt = record.publishedAt,
        )
    }

    /**
     * The typed per-run snapshot (design notes, D24; issue #277) for a caller
     * that is **not** the workflow — an HTTP handler, webhook, or dashboard:
     * the run header (status, `updatedAt`, `fence`), the payload-less step
     * rows, the run's `SCHEDULED` timers, and its open `WAITING` signal/update
     * waits, in one call. `null` means **never started** (no header and no
     * child rows); a headerless run whose child rows exist answers a snapshot
     * with a `null` header.
     *
     * Deliberately read-only (D24): the query never touches the workflow
     * header — a touch would reset the retention clock (D20 cost (b)), so
     * every dashboard poll would keep closed runs alive forever — and is never
     * fence-checked (a stale read cannot resurrect anything). A prune
     * committing mid-snapshot surfaces as a partial view (a terminal header
     * beside some already-deleted children) or `null` on the next call — the
     * D21 honesty: the snapshot answers exactly what the journal answers at
     * read time. **Never call [queryRun] inside a workflow body**: a query is
     * not journaled, so a crash-replayed workflow would re-query
     * non-deterministically (D1/D2) — the same exclusion [pollEvent] documents.
     *
     * Fails fast with [UnsupportedOperationException] if [journal] does not
     * implement [RunQuery].
     */
    public suspend fun queryRun(journal: Journal, workflowId: WorkflowId): RunSnapshot? {
        val runQuery = journal as? RunQuery
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement RunQuery",
            )
        return runQuery.queryRun(workflowId)
    }

    /**
     * "What did step [stepName] record?" (design notes, D24): the [pollEvent]
     * shape applied to a completed step record — one primary-key lookup
     * ([Journal.lookup], no optional capability needed), the recorded payload
     * decoded through [codec] (D7) under the D23 codec rules verbatim: `null`
     * when the step has not completed (absent, RUNNING, or FAILED — a
     * failure's detail stays a row-level read via [queryRun], not a decode),
     * a `null` payload decoding only into a nullable type, and payload drift
     * surfacing as [PayloadDecodeException].
     *
     * **Never call [readStepResult] inside a workflow body**: a step's own
     * replay returns its recorded value, and a mid-body read of *another*
     * step's record is replay-nondeterministic (D1/D2) — the same exclusion
     * [pollEvent] documents.
     */
    // LongParameterList: journal, workflow handle, step name, serializer, and codec are the
    // independent D24/D7 read knobs with production defaults (same rationale as pollEvent).
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> readStepResult(
        journal: Journal,
        workflowId: WorkflowId,
        stepName: String,
        codec: StepCodec = JsonStepCodec(),
    ): T? = readStepResult(journal, workflowId, stepName, serializer<T>(), codec)

    /** Explicit-serializer overload of [readStepResult] (design notes, D7) for callers holding a [KSerializer] directly. */
    // LongParameterList: mirrors the reified overload's independent knobs one-to-one.
    @Suppress("LongParameterList")
    public suspend fun <T> readStepResult(
        journal: Journal,
        workflowId: WorkflowId,
        stepName: String,
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
    ): T? {
        require(stepName.isNotBlank()) { "stepName must not be blank" }
        // The null check is on the outcome (not-completed -> null); a null payload still
        // goes through the D7 decode rule (nullable type only, PayloadDecodeException else).
        val outcome = journal.lookup(StepRef(workflowId, stepName)) as? StepOutcome.Completed ?: return null
        return codec.decodePayload(outcome.payload, serializer) {
            "step '$stepName' of workflow '$workflowId' completed"
        }
    }

    /**
     * Shared poll loop behind [enqueueAndAwait] / [enqueueAndAwaitOrNull]: reads the
     * item row every [pollInterval] (paced through [delayFn], which is also the
     * virtual-time seam under test — the deadline itself is measured on [clock]);
     * resolves the decoded result on `COMPLETED`, raises [QueueItemFailedException]
     * on `FAILED` / `DEAD`, returns `null` once [timeout] (when non-null) has elapsed
     * on [clock] without a terminal outcome. Returns `null` only through that timeout
     * path or a result step completed without a payload.
     *
     * A missing item row mid-await is "vanished after seen" — the awaited item
     * provably existed at enqueue/dedup time, so only a retention prune can remove
     * it — and raises [QueueItemPrunedException] immediately (design notes, D20)
     * instead of spinning to the timeout.
     *
     * An [EnqueueResult.Refused] enqueue (design notes, D22; issue #167) has no item
     * row to poll — it raises [QueueItemRefusedException] before the loop starts.
     * `null` stays reserved for the timeout; [EnqueueResult.Duplicate] still awaits
     * the existing item.
     */
    // LongParameterList: internal helper threading the full D18/D7 await contract
    // (item handle, result decode, poll pacing, timeout, clock, delay seam) between
    // the two public entry points.
    @PublishedApi
    @Suppress("LongParameterList")
    internal suspend fun <R> awaitEnqueuedQueueItem(
        journal: Journal,
        enqueued: EnqueueResult,
        queueName: String,
        resultStepName: String?,
        resultSerializer: KSerializer<R>,
        codec: StepCodec,
        pollInterval: Duration,
        timeout: Duration?,
        clock: Clock,
        delayFn: suspend (Duration) -> Unit,
    ): R? {
        val queueJournal = validatedQueueJournal(journal)
        validateAwaitArgs(queueName, resultStepName, pollInterval, timeout)
        val deadline = timeout?.let { clock.now().plus(it) }
        val itemId = enqueuedItemId(enqueued)
        while (true) {
            // Vanished after seen (D20): the item existed at enqueue/dedup time, so a
            // missing row mid-await is always a retention prune — typed failure, no spin.
            val item = queueJournal.getQueueItem(itemId)
                ?: throw QueueItemPrunedException(itemId = itemId, queueName = queueName)
            when (item.status) {
                QueueItemStatus.COMPLETED -> return resolveAwaitedResult(
                    journal, item.workflowId, resultStepName, resultSerializer, codec,
                )
                QueueItemStatus.FAILED, QueueItemStatus.DEAD ->
                    throw QueueItemFailedException(
                        itemId = item.itemId,
                        queueName = item.queueName,
                        workflowId = item.workflowId,
                        status = item.status,
                        attempts = item.attempts,
                    )
                QueueItemStatus.PENDING, QueueItemStatus.RUNNING -> Unit
            }
            if (deadline != null && !clock.now().isBefore(deadline)) return null
            delayFn(pollInterval)
        }
    }

    /** Fail-fast [UnsupportedOperationException] when the backend lacks the [QueueJournal] capability. */
    private fun validatedQueueJournal(journal: Journal): QueueJournal =
        journal as? QueueJournal
            ?: throw UnsupportedOperationException(
                "this journal backend (${journal::class.qualifiedName}) does not implement QueueJournal",
            )

    /**
     * The awaited item's id, or the D22 typed refusal (issue #167): a
     * [EnqueueResult.Refused] enqueue persisted no row, so there is nothing to poll —
     * [QueueItemRefusedException] is raised before the wait starts.
     */
    private fun enqueuedItemId(enqueued: EnqueueResult): QueueItemId = when (enqueued) {
        is EnqueueResult.Refused -> throw QueueItemRefusedException(
            queueName = enqueued.queueName,
            maxDepth = enqueued.maxDepth,
            currentDepth = enqueued.currentDepth,
        )
        is EnqueueResult.Accepted -> enqueued.itemId
        is EnqueueResult.Duplicate -> enqueued.itemId
    }

    /** Validates the caller-facing await knobs shared by both public entry points (issue #108). */
    // LongParameterList: mirrors the public signature's independent knobs one-to-one.
    @Suppress("LongParameterList")
    private fun validateAwaitArgs(
        queueName: String,
        resultStepName: String?,
        pollInterval: Duration,
        timeout: Duration?,
    ) {
        require(queueName.isNotBlank()) { "queueName must not be blank" }
        require(resultStepName == null || resultStepName.isNotBlank()) {
            "resultStepName must not be blank when provided"
        }
        require(!pollInterval.isNegative && !pollInterval.isZero) {
            "pollInterval must be positive, got $pollInterval"
        }
        require(timeout == null || !timeout.isNegative) { "timeout must not be negative, got $timeout" }
    }

    /**
     * Reads the consumer's journaled result step for a `COMPLETED` item (issue #108):
     * [StepOutcome.Completed]'s payload decoded via [codec] into `R` (`null` payload
     * stays `null`), `Unit` for resultless awaits, fail-fast [IllegalStateException]
     * when the configured [resultStepName] was never journalled as `Completed`.
     */
    // LongParameterList: the helper mirrors the await contract's read side (journal,
    // workflow handle, configured result step, codec pair) — no param is droppable.
    @Suppress("LongParameterList")
    private suspend fun <R> resolveAwaitedResult(
        journal: Journal,
        workflowId: WorkflowId,
        resultStepName: String?,
        resultSerializer: KSerializer<R>,
        codec: StepCodec,
    ): R? {
        if (resultStepName == null) {
            @Suppress("UNCHECKED_CAST") // callers validated R == Unit for resultless awaits
            return Unit as R
        }
        val outcome = journal.lookup(StepRef(workflowId, resultStepName))
        if (outcome !is StepOutcome.Completed) {
            throw IllegalStateException(
                "queue item workflow ${workflowId.value} completed, but result step '$resultStepName' " +
                    "was never journalled as Completed — check resultStepName against the consumer handler",
            )
        }
        return outcome.payload?.let { codec.decode(it, resultSerializer) }
    }

    @PublishedApi
    internal const val DEFAULT_AWAIT_POLL_INTERVAL_MILLIS: Long = 500L

    /**
     * The resource [VERSION] reads (classloader-relative name — the package
     * path every published module's jar carries, issue #209).
     */
    private const val VERSION_RESOURCE = "dev/suspendo/version.properties"

    /** The [VERSION] fallback for a missing or unreadable version resource. */
    private const val UNKNOWN_VERSION = "unknown"

    /** [VERSION]'s initial read through [Suspendo]'s own classloader. */
    private fun readVersion(): String = versionFrom(Suspendo::class.java.classLoader)

    /**
     * Reads the `version` key of [VERSION_RESOURCE] through [loader] — the
     * seam the version-reader specs use to exercise the fallbacks (#209):
     * a loader that cannot see the resource, an unreadable stream, or a blank
     * value all answer [UNKNOWN_VERSION]. Never throws: [VERSION] must work
     * in every environment, including bare jars and hostile classloaders.
     */
    // TooGenericExceptionCaught: the fallback rule covers any classloader or
    // stream failure — the version string must never be the reason a caller
    // crashes.
    @Suppress("TooGenericExceptionCaught")
    internal fun versionFrom(loader: ClassLoader?): String {
        if (loader == null) return UNKNOWN_VERSION
        return try {
            loader.getResourceAsStream(VERSION_RESOURCE)?.use { stream ->
                val properties = Properties()
                properties.load(stream)
                properties.getProperty("version")?.takeIf { it.isNotBlank() } ?: UNKNOWN_VERSION
            } ?: UNKNOWN_VERSION
        } catch (_: Exception) {
            UNKNOWN_VERSION
        }
    }
}
