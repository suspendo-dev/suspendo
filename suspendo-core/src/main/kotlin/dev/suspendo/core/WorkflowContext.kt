package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration

/**
 * Receiver of a [Suspendo.workflow] body — the handle through which workflow
 * code executes durable steps and durable sleeps.
 *
 * One instance exists per workflow *invocation*: a fresh instance is created
 * on every replay, so the per-invocation name registries never leak across
 * runs (see [step] and [delayUntil]).
 *
 * M1 execution model: steps run sequentially inside the workflow body.
 * Concurrent `step` calls within one workflow are a later-milestone concern
 * (deferred to a later milestone — see the design notes, "Deferred (deliberately)").
 */
// TooManyFunctions: awaitUpdate / awaitUpdateOrNull / replyUpdate (D19) and
// publishEvent (D21) extend the durable-wait/publish surface on the same receiver
// as the D17 signal waits — splitting them off would fragment the API the yield
// model (D1/D2) requires to be one receiver.
// LongParameterList: the D10 v2 knobs (schemaMismatchPolicy + onSchemaMismatch)
// and the M19 completion hook (onStepCompleted, issue #288) are the
// invocation-level replay/metrics seams with production defaults, same
// rationale as Suspendo.workflow's clock/delay.
@Suppress("TooManyFunctions", "LongParameterList")
public class WorkflowContext internal constructor(
    public val workflowId: WorkflowId,
    private val journal: Journal,
    public val clock: Clock,
    private val delayFn: suspend (KotlinDuration) -> Unit,
    private val schemaMismatchPolicy: SchemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
    private val onSchemaMismatch: (SchemaMismatchEvent) -> Unit = {},
    private val onStepCompleted: (StepCompletedEvent) -> Unit = {},
) {

    private val declaredStepNames = mutableSetOf<String>()

    private val declaredTimerNames = mutableSetOf<String>()

    private val declaredSignalWaitNames = mutableSetOf<String>()

    /**
     * The guarded replay start (design notes, D20; issue #140): every journaled
     * access of this invocation is admitted through this guard until the first
     * [Journal.markRunning] makes the run-header prune-excluded. A prune that
     * commits under a parked replay is detected at the next access and aborts
     * the invocation with [WorkflowHistoryPrunedException] — never a write.
     */
    private val guard = ReplayGuard(journal, workflowId)

    /**
     * Executes one durable step (design notes, D2 + D3 + D8 + D11).
     *
     * Journal semantics for `([workflowId], [name])`:
     *  1. A *completed* record short-circuits the step — the recorded payload
     *     is returned and [block] is **never run**.
     *  2. No record (or a *failed* record, which is not terminal) → the step
     *     runs up to `[retry].maxAttempts` times: [Journal.markRunning] is
     *     journaled before each attempt, then [block] runs. Every journaled
     *     write here (`markRunning`, the completion, the failure) is
     *     fence-checked (issue #223): an admin kill or retry that committed
     *     under this invocation aborts it with [WorkflowFenceChangedException]
     *     before the write lands — the admin verdict stands; the legitimate
     *     path back is a fresh adoption (the next claim, after a retry).
     *     - Success → the payload is journaled as `Completed` (superseding any
     *       earlier `Failed` attempt) and returned.
     *     - [block] throws → a `Failed(message, retryable, attempt)` record is
     *       journaled with `retryable = attempt < retry.maxAttempts`. If
     *       attempts remain, the engine waits via its injectable delay functor
     *       for `retry.delayAfter(attempt)` and tries again; once exhausted,
     *       single-attempt steps (`maxAttempts == 1`) rethrow the original
     *       exception unchanged, while multi-attempt steps fail with
     *       [StepRetriesExhaustedException] carrying all attempt causes.
     *     - [block] exceeds [timeout] → the block coroutine is cancelled
     *       (`kotlinx.coroutines.withTimeout`, measured **per attempt** — each
     *       retry gets a fresh window) and the timeout is journaled as a
     *       `Failed(timeout message, retryable, attempt)` and treated exactly
     *       like a thrown failure: it shares the retry budget and attempt
     *       counter with thrown failures, and as the final failure it surfaces
     *       as [StepTimedOutException] (single-attempt) or as the last cause of
     *       [StepRetriesExhaustedException] (multi-attempt). The default
     *       [KotlinDuration.INFINITE] disables the timeout entirely — steps
     *       that do not opt in keep the exact pre-timeout semantics.
     *     - [kotlinx.coroutines.CancellationException] propagates immediately **without**
     *       journaling a failure and **without** retrying — a cancelled step is
     *       unfinished, not failed, so a later replay re-executes it (design
     *       notes, D9). This covers **external** cancellation
     *       only; the engine's own timeout cancellation is converted to a step
     *       failure (above). An outer `withTimeout` cancelling the whole
     *       workflow counts as external: it reaches the engine as a
     *       [kotlinx.coroutines.TimeoutCancellationException], but only after this coroutine is
     *       already cancelled, which is how the two are told apart. A
     *       [kotlinx.coroutines.TimeoutCancellationException] from a `withTimeout`
     *       **inside** the body is neither: it is an ordinary body failure — journaled
     *       with its own message under the step's retry policy, never reported as the
     *       engine's (possibly infinite) window (issue #243 finding 4).
     *
     * Retry attempt counting is scoped to one workflow invocation in M1
     * (cross-restart retry budgets belong to recovery, design notes D5).
     *
     * # IDEMPOTENCY — READ BEFORE WRITING STEP BODIES
     *
     * A crash between the block's side effects and the journal write — or a
     * retry after a partial failure — re-executes [block] with no memory of
     * the interrupted attempt. Every step body (especially any step opting
     * into [retry]) must therefore be idempotent, or its external effects must
     * be deduplicated with an idempotency key of `workflowId + step name`.
     * This is the workflow author's responsibility — the same contract
     * DBOS/Restate give their users; the engine cannot make arbitrary code
     * idempotent.
     *
     * ## Timeout does not un-happen anything
     *
     * A [timeout] fires by **cancelling** the block coroutine — and
     * cancellation is cooperative: the block stops at its next suspension
     * point, but a side effect it already performed (an HTTP call sent, a row
     * written, an email dispatched) **has happened**. The journaled timeout
     * failure and any retry then run the body again on top of those effects.
     * A step that sets [timeout] — even more than one that only opts into
     * [retry] — must be idempotent under partial execution, or its effects
     * must carry an idempotency key of `workflowId + step name`.
     *
     * Step names are unique per workflow invocation: registering [name] twice
     * in one run fails fast with [DuplicateStepException] (the journal is
     * keyed by workflow id + step name, so a duplicate would make records
     * ambiguous). Replays are exempt — each invocation tracks its own names.
     *
     * This raw overload stores and returns an opaque `String?` payload directly
     * (the journal's native currency). For typed results encoded through
     * [StepCodec] (design notes, D7 + D23), pass the type argument explicitly —
     * `step<Order>("fetch") { ... }` — or pass `codec = ...` / `serializer = ...`;
     * omitting `<T>` always binds to this raw `String?` overload (so a block
     * returning another type reports a `String?` mismatch rather than inferring
     * `T`). Raw and typed payloads are not interchangeable on the same step name:
     * a typed `step<String>` stores JSON (`"y"`), whereas this raw overload stores
     * plain text (`y`).
     *
     * Every completion also records the step's schema hash (design notes, D10
     * v2; issue #267) — for this overload always SHA-256 over
     * `(name, version 1, "raw")`: the raw overload carries no `version` knob,
     * so an intentional schema version lives on the typed [step] overloads.
     *
     * A [WorkflowYieldedException] escaping [block] (a durable sleep started
     * inside a step) propagates immediately **without** journaling a failure
     * and **without** retrying — a yielded step is asleep, not failed; the
     * resumed run re-executes it and the sleep continues from the journal
     * record (see [delayUntil]).
     */
    // LongParameterList: timeout and retry are independent opt-in knobs of a
    // durable step (D8 + D11); every caller uses named arguments, so the
    // defaults keep the plain `step(name) { ... }` shape. Same rationale as
    // Suspendo.workflow's suppress.
    @Suppress("LongParameterList")
    public suspend fun step(
        name: String,
        timeout: KotlinDuration = KotlinDuration.INFINITE,
        retry: RetryPolicy = RetryPolicy.none,
        block: suspend () -> String?,
    ): String? = executeNamedStep(
        name, timeout, retry, StepSchemaHash.ofRaw(name, DEFAULT_SCHEMA_VERSION), DEFAULT_SCHEMA_VERSION, block,
    )

    /**
     * Typed durable step over [StepCodec] (design notes, D7 + D23): executes
     * [block] through the exact same step-name registry ([DuplicateStepException]),
     * guarded replay lookup (D20), retry/timeout engine (D8 + D11), and admin-fence
     * checks (#223) as the raw [step] overload, encoding the result via [codec]
     * inside the attempt and decoding the journaled payload on return.
     *
     * Because encoding runs inside the attempt, an encoding failure is journaled
     * and retried under this step's own [retry] policy; both the first execution
     * and every replay return `codec.decode(payload, serializer)`, so workflow
     * code only ever observes values that round-tripped through the journal (D2).
     *
     * Pass the type argument explicitly — `step<Order>("fetch") { ... }` — or
     * pass `codec = ...` / `serializer = ...`; omitting `<T>` binds to the raw
     * `String?` [step] overload. For nullable results, pass a nullable type
     * argument (`step<Order?>("find") { ... }`): a `null` payload decodes cleanly
     * into `T?` and throws [PayloadDecodeException] when read as non-nullable `T`.
     * [block] is `noinline`, so non-local `return` remains illegal just as in the
     * raw [step] overload.
     *
     * Every completion also records the step's schema hash (design notes, D10
     * v2; issue #267): SHA-256 over `(name, [version],` the canonical
     * `SerialDescriptor` tree of `T)`, computed from the decoded shape before
     * any encoding — the [codec]'s wire format never participates. Bump
     * [version] when the step's logic or result shape changes under the same
     * name; the recorded hash is what the replay-time compatibility check
     * (D10 v2, issue #268) compares under [Suspendo.workflow]'s
     * `schemaMismatchPolicy` — a journaled old-shape payload fails fast,
     * warns, or proceeds there before this step decodes anything.
     */
    // LongParameterList: timeout, retry, codec, and version are independent
    // knobs of a typed durable step (D7 + D8 + D11 + D23 + D10 v2); defaults
    // keep `step<T>(name) { ... }` concise and every existing call shape binding.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> step(
        name: String,
        timeout: KotlinDuration = KotlinDuration.INFINITE,
        retry: RetryPolicy = RetryPolicy.none,
        codec: StepCodec = JsonStepCodec(),
        version: Int = 1,
        noinline block: suspend () -> T,
    ): T = step(name, serializer<T>(), timeout, retry, codec, version, block)

    /**
     * Explicit-serializer overload of typed [step] (design notes, D7 + D23) for
     * callers holding a [KSerializer] directly. Records the D10 v2 schema hash
     * over `(name, [version], serializer.descriptor)` with every completion,
     * exactly like the reified overload.
     */
    // LongParameterList: explicit serializer plus the independent timeout, retry, codec, and version knobs.
    @Suppress("LongParameterList")
    public suspend fun <T> step(
        name: String,
        serializer: KSerializer<T>,
        timeout: KotlinDuration = KotlinDuration.INFINITE,
        retry: RetryPolicy = RetryPolicy.none,
        codec: StepCodec = JsonStepCodec(),
        version: Int = 1,
        block: suspend () -> T,
    ): T {
        val schemaHash = StepSchemaHash.ofDescriptor(name, version, serializer.descriptor)
        val payload: String? =
            executeNamedStep(name, timeout, retry, schemaHash, version) { codec.encode(block(), serializer) }
        return codec.decodePayload(payload, serializer) {
            "Step '$name' in workflow '${workflowId.value}' completed"
        }
    }

    /**
     * The shared named-step path every `step` overload funnels through (D23):
     * the per-invocation name registry ([DuplicateStepException]), the guarded
     * replay lookup (D20), and the retry/timeout engine — with the overload's
     * precomputed schema hash (D10 v2) threaded into the completion write.
     */
    // LongParameterList: timeout and retry are the step's independent opt-in knobs;
    // schemaHash and version are the D10 v2 completion fingerprint threaded into
    // journal.complete and the mismatch exception.
    @Suppress("LongParameterList")
    private suspend fun executeNamedStep(
        name: String,
        timeout: KotlinDuration,
        retry: RetryPolicy,
        schemaHash: String,
        version: Int,
        block: suspend () -> String?,
    ): String? {
        if (!declaredStepNames.add(name)) {
            throw DuplicateStepException(workflowId, name)
        }
        val ref = StepRef(workflowId, name)
        val recorded = guard.access { journal.lookup(ref) }
        if (recorded is StepOutcome.Completed) {
            checkReplaySchema(name, recorded, schemaHash, version)
            return recorded.payload
        }
        // The replay branch above returns before this call — the completed
        // record short-circuits the step — so onStepCompleted observes exactly
        // the first-run executions (issue #288).
        return executeStepWithRetries(guard, journal, delayFn, clock, ref, timeout, retry, schemaHash, onStepCompleted, block)
    }

    /**
     * The replay-time compatibility check (design notes, D10 v2; issue #268):
     * on the `COMPLETED` lookup branch, a detected mismatch
     * ([isSchemaMismatch] — NULL on either side never mismatches, so
     * pre-guardrail and D13-legacy rows sail through) is exposed as a
     * [SchemaMismatchEvent] and the configured [SchemaMismatchPolicy] applies
     * **before** the caller returns or decodes the payload.
     */
    private fun checkReplaySchema(name: String, recorded: StepOutcome.Completed, currentHash: String, version: Int) {
        val recordedHash = recorded.schemaHash
        if (!isSchemaMismatch(recordedHash, currentHash)) return
        onSchemaMismatch(
            SchemaMismatchEvent(workflowId, name, requireNotNull(recordedHash), currentHash, schemaMismatchPolicy),
        )
        when (schemaMismatchPolicy) {
            SchemaMismatchPolicy.WARN_AND_CONTINUE -> EngineLog.warn(
                "schema mismatch in workflow '${workflowId.value}', step '$name': recorded hash " +
                    "'$recordedHash' differs from the current code's hash '$currentHash' " +
                    "(schema version $version); continuing with the recorded payload " +
                    "(SchemaMismatchPolicy.WARN_AND_CONTINUE)",
            )
            SchemaMismatchPolicy.FAIL_FAST -> throw StepSchemaMismatchException(
                workflowId, name, requireNotNull(recordedHash), currentHash, version,
            )
            SchemaMismatchPolicy.IGNORE -> Unit
        }
    }

    /**
     * Executes an external side effect with write-ahead intent journaling (design notes, D12).
     *
     * Before invoking [block], the engine durably records an [SideEffectStatus.INTENT_RECORDED]
     * row carrying `(workflowId, name)` and [idempotencyKey]; after [block] returns, it
     * records [SideEffectStatus.COMPLETED] with the returned payload.
     *
     * Replay semantics:
     * - `COMPLETED` → skips [block] and returns the recorded payload.
     * - `INTENT_RECORDED` (crash, timeout, or error after intent commit — W2/W3/W4) → under
     *   the default [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION], refuses automatic
     *   re-execution and throws [SideEffectOutcomeUnknownException] carrying the persisted
     *   idempotency key; under opt-in [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY], re-executes
     *   [block] with the exact persisted key (never minting a new key on replay) unless
     *   [maxKeyAge] is set and the persisted intent is older than [maxKeyAge], in which case
     *   the engine fails fast with [SideEffectOutcomeUnknownException] instead of reusing an
     *   expired remote key.
     * - `FAILED` → throws [SideEffectFailedException] without re-running [block].
     *
     * Known-failed outcomes (issue #290): when [block] throws and [isOutcomeKnownFailed]
     * matches the failure under [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION], the
     * engine commits [SideEffectStatus.FAILED] via [SideEffectJournal.failSideEffect] and
     * throws [SideEffectFailedException] instead of escalating — the caller has declared the
     * outcome definitively known (the remote state is settled), so the record ends terminal
     * and replays keep failing with the same exception. The predicate is consulted only for
     * a deterministic body failure — never an engine timeout (the remote outcome is unknown
     * by definition), never a cancellation, and not on replay of an `INTENT_RECORDED` row
     * (nothing in-process to classify) — and it is out of scope under
     * [SideEffectRecoveryPolicy.IDEMPOTENT_RETRY] entirely. Defaults to `{ false }`: without
     * a predicate, every failure escalates exactly as before.
     *
     * Fails fast with [UnsupportedOperationException] if the backing [Journal] does not
     * implement [SideEffectJournal], with [IllegalArgumentException] if [idempotencyKey] is
     * blank, [maxKeyAge] is non-positive, or [SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION]
     * is combined with `retry.maxAttempts > 1`, and with [DuplicateStepException] if [name]
     * collides with another step or side effect in this invocation.
     */
    // LongParameterList: idempotencyKey, onUnknownOutcome, timeout, retry, maxKeyAge, and
    // isOutcomeKnownFailed are independent opt-in knobs of a durable side effect (D12);
    // defaults keep the plain `sideEffect(name, idempotencyKey) { ... }` call site concise.
    @Suppress("LongParameterList")
    public suspend fun sideEffect(
        name: String,
        idempotencyKey: String = "${workflowId.value}:$name",
        onUnknownOutcome: SideEffectRecoveryPolicy = SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION,
        timeout: KotlinDuration = KotlinDuration.INFINITE,
        retry: RetryPolicy = RetryPolicy.none,
        maxKeyAge: KotlinDuration? = null,
        isOutcomeKnownFailed: (Throwable) -> Boolean = { false },
        block: suspend (persistedKey: String) -> String?,
    ): String? {
        require(idempotencyKey.isNotBlank()) { "idempotencyKey must not be blank" }
        require(maxKeyAge == null || maxKeyAge.isPositive()) {
            "maxKeyAge must be positive when provided, got $maxKeyAge"
        }
        require(onUnknownOutcome == SideEffectRecoveryPolicy.IDEMPOTENT_RETRY || retry.maxAttempts == 1) {
            "Side effect '$name' cannot combine FAIL_WITH_MANUAL_RESOLUTION with retry.maxAttempts=${retry.maxAttempts}; " +
                "opt into SideEffectRecoveryPolicy.IDEMPOTENT_RETRY when the remote API deduplicates by key"
        }
        val sideEffectJournal = journal as? SideEffectJournal
            ?: throw UnsupportedOperationException(
                "Journal backend ${journal::class.qualifiedName} does not implement SideEffectJournal; " +
                    "cannot execute sideEffect('$name') without write-ahead intent support",
            )
        if (!declaredStepNames.add(name)) {
            throw DuplicateStepException(workflowId, name)
        }
        return executeSideEffect(
            call = SideEffectCall(
                ref = StepRef(workflowId, name),
                journal = sideEffectJournal,
                clock = clock,
                idempotencyKey = idempotencyKey,
                onUnknownOutcome = onUnknownOutcome,
                timeout = timeout,
                retry = retry,
                maxKeyAge = maxKeyAge,
                isOutcomeKnownFailed = isOutcomeKnownFailed,
                delayFn = delayFn,
            ),
            guard = guard,
            block = block,
        )
    }

    /**
     * Durable sleep (design notes, D4): a journaled timer, not a parked
     * coroutine. Appends a [TimerRecord] due at `clock.now() + duration` and
     * **ends the current run invocation** by throwing
     * [WorkflowYieldedException] — the code after this call does not run
     * until the sleep is over, yet nothing is parked and no coroutine sleeps.
     *
     * The sleep is over when the journal says so. On re-invocation:
     *  - no record yet → one is scheduled, the invocation yields;
     *  - a `SCHEDULED` record whose deadline is still ahead → yields again
     *    (a replay before the timer fired keeps waiting — no re-scheduling);
     *  - a `SCHEDULED` record whose deadline has passed → the timer is
     *    consumed ([Journal.markTimerFired]) and the body **continues past
     *    the sleep**; steps already completed before it are skipped by the
     *    normal journal rules ([step]);
     *  - a `FIRED` record → already consumed on an earlier resume, continues.
     *
     * Waking the run is the timer poller's job ([TimerPoller]): it scans the
     * journal on an interval and re-invokes the workflow when a timer comes
     * due. Firing is **at-least-once** — the poller may re-deliver a timer
     * the resumed run has not consumed yet, and scans may fire late by up to
     * one scan interval; both are harmless because consumption above is
     * idempotent and time-based.
     *
     * Timer names are unique per workflow invocation (same rule as step
     * names): registering [name] twice in one run fails fast with
     * [DuplicateTimerException]. A zero or negative [duration] continues
     * immediately without scheduling anything. The journal backend must
     * implement the timer operations — backends without them fail fast via
     * the `Journal` defaults.
     */
    public suspend fun delayUntil(name: String, duration: Duration) {
        require(!duration.isNegative) { "delayUntil duration must not be negative, was $duration" }
        if (!declaredTimerNames.add(name)) {
            throw DuplicateTimerException(workflowId, name)
        }
        if (duration.isZero) return // nothing to wait for — no journal write
        val ref = TimerRef(workflowId, name)
        val timer = guard.access { journal.lookupTimer(ref) }
            ?: TimerRecord(ref, clock.now().plus(duration), TimerStatus.SCHEDULED)
                .also { record -> guard.access { journal.scheduleTimer(record) } }
        if (timer.status == TimerStatus.FIRED || !clock.now().isBefore(timer.dueAt)) {
            // the deadline has passed (fired by the poller or elapsed between
            // replays): consume the timer and continue past the sleep
            if (timer.status == TimerStatus.SCHEDULED) guard.access { journal.markTimerFired(ref) }
            return
        }
        throw WorkflowYieldedException(workflowId, YieldReason.Timer(ref))
    }

    /**
     * [delayUntil] with [duration] in `kotlin.time.Duration` (design notes, D23): converts
     * and delegates to the `java.time` original above; a non-finite [duration]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public suspend fun delayUntil(name: String, duration: KotlinDuration) {
        delayUntil(name, duration.toFiniteJavaDuration("duration"))
    }

    /**
     * Durable external signal wait (design notes, D17). Consumes the earliest `PENDING`
     * signal for `([workflowId], [signalName])` (FIFO) or registers a `WAITING` row and
     * ends the invocation with [WorkflowYieldedException] ([YieldReason.Signal]) — zero
     * parked coroutines. Replays return the recorded payload deterministically (D2) via
     * [codec] (D7).
     */
    @Suppress("UNCHECKED_CAST")
    public suspend inline fun <reified T> awaitSignal(
        name: String,
        signalName: String = name,
        codec: StepCodec = JsonStepCodec(),
    ): T = resolveSignalWait(
        SignalCall(name, signalName, deadline = null, allowTimeout = false, serializer<T>(), codec),
    ) as T

    /**
     * Bounded durable signal wait (design notes, D17): like [awaitSignal], but pins a
     * deadline of `clock.now() + timeout` on first registration (never shifted on replay).
     * When the deadline elapses without a signal, journals [SignalWaitStatus.TIMED_OUT]
     * and returns `null` (including on all future replays).
     */
    // LongParameterList: optional signalName and codec defaults keep `awaitSignalOrNull(name, timeout)` concise.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> awaitSignalOrNull(
        name: String,
        timeout: KotlinDuration,
        signalName: String = name,
        codec: StepCodec = JsonStepCodec(),
    ): T? = resolveSignalWait(
        SignalCall(
            name,
            signalName,
            deadline = computeSignalDeadline(clock, timeout),
            allowTimeout = true,
            serializer = serializer<T>(),
            codec = codec,
        ),
    )

    /**
     * Bounded durable signal wait with an explicit absolute [deadline] (design notes, D17):
     * returns the decoded signal payload, or `null` once [deadline] elapses and
     * [SignalWaitStatus.TIMED_OUT] is journaled.
     */
    // LongParameterList: optional signalName and codec defaults keep `awaitSignalOrNull(name, deadline)` concise.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> awaitSignalOrNull(
        name: String,
        deadline: Instant,
        signalName: String = name,
        codec: StepCodec = JsonStepCodec(),
    ): T? = resolveSignalWait(
        SignalCall(name, signalName, deadline, allowTimeout = true, serializer<T>(), codec),
    )

    /**
     * Durable update wait (design notes, D19): the update twin of [awaitSignal] — consumes
     * the earliest `PENDING` update for `([workflowId], [updateName])` (FIFO) or registers a
     * `WAITING` row and ends the invocation with [WorkflowYieldedException]
     * ([YieldReason.Signal] — the D17 yield machinery byte-for-byte unchanged). Replays
     * return the recorded payload deterministically (D2) via [codec] (D7).
     *
     * There is no busy rejection (D19 hard part 2): an update sent while this run is
     * mid-step buffers as `PENDING` and is consumed at this, the run's next await point —
     * an answer arrives when the run awaits, never mid-step. Updates sent for a run whose
     * header is already terminal were rejected at the producer ([SendUpdateResult.WorkflowAlreadyTerminal]).
     *
     * Wait names are unique per workflow invocation ([DuplicateSignalWaitException]); they
     * are shared with the [awaitSignal] registry because both wait kinds key the same
     * D17 wait table.
     */
    @Suppress("UNCHECKED_CAST")
    public suspend inline fun <reified T> awaitUpdate(
        name: String,
        updateName: String = name,
        codec: StepCodec = JsonStepCodec(),
    ): T = resolveUpdateWait(
        SignalCall(name, updateName, deadline = null, allowTimeout = false, serializer<T>(), codec),
    ) as T

    /**
     * Bounded durable update wait (design notes, D19 + D17): like [awaitUpdate], but pins a
     * deadline of `clock.now() + timeout` on first registration (never shifted on replay —
     * the workflow-side half of the D19 deadline pair). When the deadline elapses without an
     * update, journals [SignalWaitStatus.TIMED_OUT] and returns `null` (including on all
     * future replays).
     */
    // LongParameterList: optional updateName and codec defaults keep `awaitUpdateOrNull(name, timeout)` concise.
    @Suppress("LongParameterList")
    public suspend inline fun <reified T> awaitUpdateOrNull(
        name: String,
        timeout: KotlinDuration,
        updateName: String = name,
        codec: StepCodec = JsonStepCodec(),
    ): T? = resolveUpdateWait(
        SignalCall(
            name,
            updateName,
            deadline = computeSignalDeadline(clock, timeout),
            allowTimeout = true,
            serializer = serializer<T>(),
            codec = codec,
        ),
    )

    /**
     * Journals the reply for the update consumed at wait [name] onto that wait row
     * (design notes, D19) — the durable answer [UpdateHandle.reply] polls for. The
     * wait row exists and is resolved exactly when an earlier [awaitUpdate] returned
     * at this [name], so on every replay this call finds the reply already recorded
     * ([UpdateReplyStatus.ALREADY_REPLIED], first reply wins) and every replay
     * observes the same reply per D2.
     *
     * Fails fast with [UnsupportedOperationException] if the backing [Journal] does not
     * implement [UpdateJournal], and with [IllegalStateException] if no resolved wait
     * exists at [name] (replying without a consumed update is a workflow-authoring drift).
     */
    public suspend inline fun <reified T> replyUpdate(
        name: String,
        reply: T?,
        codec: StepCodec = JsonStepCodec(),
    ) {
        replyUpdate(name, reply, serializer<T>(), codec)
    }

    /**
     * Explicit-serializer overload of [replyUpdate] (design notes, D7) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus codec default (same rationale as sendSignal).
    @Suppress("LongParameterList")
    public suspend fun <T> replyUpdate(
        name: String,
        reply: T?,
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
    ) {
        require(name.isNotBlank()) { "update reply wait name must not be blank" }
        val updateJournal = journal as? UpdateJournal
            ?: throw UnsupportedOperationException(
                "Journal backend ${journal::class.qualifiedName} does not implement UpdateJournal; " +
                    "cannot reply to update wait '$name'",
            )
        val encoded = codec.encode(reply, serializer)
        val recorded = guard.access { updateJournal.recordUpdateReply(workflowId, name, encoded) }
        when (recorded) {
            UpdateReplyStatus.RECORDED, UpdateReplyStatus.ALREADY_REPLIED -> Unit
            UpdateReplyStatus.NO_WAIT -> throw IllegalStateException(
                "update reply for wait '$name' in workflow '$workflowId' has no resolved wait — " +
                    "replyUpdate must follow a consumed awaitUpdate at the same wait name",
            )
        }
    }

    /**
     * Publishes an outbound workflow event (design notes, D21): an engine-journaled
     * write of the latest value for `(workflowId, name)`, admitted through the guarded
     * replay start (`guard.access`, D20/#140) exactly like [replyUpdate] — a prune
     * committing under a parked replay aborts the invocation with
     * [WorkflowHistoryPrunedException] before the publish can write.
     *
     * Latest-write-wins per `(workflowId, name)`: re-publishing a name **is** the
     * primitive (the "progress is 3 of 10" overwrite shape), so — unlike steps,
     * timers, and waits — there is deliberately **no duplicate-name registry**:
     * publishing the same name twice in one invocation is legal and the last write
     * wins. Replay safety comes from the storage PK, not from comparison: a
     * deterministic body re-publishes the same name+value onto the same row (a
     * refresh of the backend-clock publish instant), never duplicating. The publish
     * exists only on [WorkflowContext] — there is no producer-side `Suspendo.publishEvent`
     * — so publish-after-terminal is impossible by construction (a body only executes
     * under a non-terminal claim).
     *
     * Fails fast with [UnsupportedOperationException] if the backing [Journal] does
     * not implement [EventJournal], and with [IllegalArgumentException] if [name]
     * is blank.
     */
    public suspend inline fun <reified T> publishEvent(
        name: String,
        value: T?,
        codec: StepCodec = JsonStepCodec(),
    ) {
        publishEvent(name, value, serializer<T>(), codec)
    }

    /**
     * Explicit-serializer overload of [publishEvent] (design notes, D7) for callers
     * holding a [KSerializer] directly.
     */
    // LongParameterList: explicit serializer plus codec default (same rationale as sendSignal).
    @Suppress("LongParameterList")
    public suspend fun <T> publishEvent(
        name: String,
        value: T?,
        serializer: KSerializer<T>,
        codec: StepCodec = JsonStepCodec(),
    ) {
        require(name.isNotBlank()) { "event name must not be blank" }
        val eventJournal = journal as? EventJournal
            ?: throw UnsupportedOperationException(
                "Journal backend ${journal::class.qualifiedName} does not implement EventJournal; " +
                    "cannot publish event '$name'",
            )
        val encoded = codec.encode(value, serializer)
        guard.access { eventJournal.publishEventRecord(workflowId, name, encoded) }
    }

    /**
     * Update twin of [resolveSignalWait]: enforces the [UpdateJournal] capability
     * (fail-fast posture, D19), then reuses the D17 wait state machine unchanged —
     * an update wait **is** a signal wait keyed by `signal_name = updateName`.
     */
    @PublishedApi
    internal suspend fun <T> resolveUpdateWait(call: SignalCall<T>): T? {
        if (journal !is UpdateJournal) {
            throw UnsupportedOperationException(
                "Journal backend ${journal::class.qualifiedName} does not implement UpdateJournal; " +
                    "cannot await update '${call.signalName}' at wait '${call.waitName}'",
            )
        }
        if (!declaredSignalWaitNames.add(call.waitName)) {
            throw DuplicateSignalWaitException(workflowId, call.waitName)
        }
        return guard.access { call.execute(workflowId, journal, clock) }
    }

    @PublishedApi
    internal suspend fun <T> resolveSignalWait(call: SignalCall<T>): T? {
        if (!declaredSignalWaitNames.add(call.waitName)) {
            throw DuplicateSignalWaitException(workflowId, call.waitName)
        }
        return guard.access { call.execute(workflowId, journal, clock) }
    }

    /**
     * Runs a host-side terminal verdict — [write] — under the same guarded touch
     * rule as every journaled access (design notes, D20; issue #140). Worker
     * loops and pollers finalize a run **outside** any journaled access, in the
     * gap between the invocation's last guarded touch and the verdict write; a
     * prune committing inside that gap must not be overridden by the verdict.
     * When this invocation anchored a fence at its first touch, [write] is
     * admitted only if a fresh touch still finds the header **and** its admin
     * fence is unchanged — a pruned header aborts with
     * [WorkflowHistoryPrunedException] and a moved fence (an [AdminWriteOps]
     * kill or retry committed under the invocation, issue #223) aborts with
     * [WorkflowFenceChangedException], [write] never running, so the verdict
     * cannot resurrect a header over emptied journal or overwrite the admin
     * verdict. An invocation that never anchored a fence (a first run, or a
     * headerless legacy run the prune never selects) writes unconditionally —
     * creating a header is the documented issue #60 finalization semantics.
     *
     * Call this inside the workflow body (the [WorkflowContext] receiver exists
     * only there), immediately after the work whose verdict [write] records —
     * the touch and the write then run back-to-back, with no user code in
     * between.
     */
    public suspend fun finalizeRun(write: suspend () -> Unit) {
        guard.admitFinalization(write)
    }
}

/**
 * The schema version the raw [WorkflowContext.step] overload always records
 * (D10 v2): the raw overload keeps its exact signature and default behavior —
 * no `version` knob — so its hash is SHA-256 over `(name, 1, "raw")`.
 */
private const val DEFAULT_SCHEMA_VERSION = 1

// LongParameterList: private retry driver for WorkflowContext.step — threads
// the replay guard, journal, delay functor, clock (the duration measurement's
// time source), independent opt-in step knobs, the D10 v2 schema hash, and the
// onStepCompleted hook untouched.
@Suppress("LongParameterList")
private suspend fun executeStepWithRetries(
    guard: ReplayGuard,
    journal: Journal,
    delayFn: suspend (KotlinDuration) -> Unit,
    clock: Clock,
    ref: StepRef,
    timeout: KotlinDuration,
    retry: RetryPolicy,
    schemaHash: String,
    onStepCompleted: (StepCompletedEvent) -> Unit,
    block: suspend () -> String?,
): String? {
    val causes = mutableListOf<Throwable>()
    // The duration measurement (issue #288): the engine clock read at the
    // start of the first attempt, paired with the read at the journaled
    // completion — every retry backoff wait lands in between, so the value is
    // the step's full first-run execution time on this invocation.
    val startedAt = clock.now()
    for (attempt in 1..retry.maxAttempts) {
        // The guarded write (D20 + issue #223): the touch preceding this call
        // is what makes the first markRunning safe — a prune that committed
        // under the parked replay aborts here, before the header-resurrecting
        // upsert, and a fence that moved (an admin kill or retry) aborts the
        // stale writer. The first successful markRunning flips the header to
        // the prune-excluded RUNNING and ends the guard for reads; the step
        // writes below keep re-touching and comparing the fence.
        guard.admitStepWrite { journal.markRunning(ref) }
        guard.endAtMarkRunning()
        when (val result = runAttempt(timeout, block)) {
            is AttemptOutcome.Completed -> {
                guard.admitStepWrite { journal.complete(ref, StepOutcome.Completed(result.payload, schemaHash)) }
                // Fired after the completion is journaled (issue #288): the
                // histogram counts durable outcomes, not in-flight guesses.
                onStepCompleted(
                    StepCompletedEvent(
                        workflowId = ref.workflowId,
                        stepName = ref.name,
                        duration = Duration.between(startedAt, clock.now()),
                        attempt = attempt,
                    ),
                )
                return result.payload
            }
            is AttemptOutcome.Failed -> {
                val effectiveFailure = classifyFailure(result.failure, ref, timeout, result.kind)
                if (effectiveFailure == null) {
                    // a cancelled step is unfinished, a yielded step is asleep — neither is failed or retried
                    throw result.failure
                }
                val willRetry = attempt < retry.maxAttempts
                guard.admitStepWrite {
                    journal.fail(ref, StepOutcome.Failed(effectiveFailure.message, retryable = willRetry, attempt = attempt))
                }
                causes += effectiveFailure
                if (willRetry) {
                    delayFn(retry.delayAfter(attempt))
                }
            }
        }
    }
    throw exhaustedException(ref, causes)
}

/**
 * The guarded replay start (design notes, D20; issues #140 and #223): a
 * retention prune serializes against `AdminWriteOps.retry` but not against a
 * **run start** — a direct re-invocation of a terminal id reads its history
 * through lock-free `lookup`s and only later writes its first `markRunning`,
 * and a prune winning that window leaves a live header over an emptied journal
 * (the next replay re-executes completed steps). The guard closes the window:
 * until the invocation's first [Journal.markRunning] flips the header to the
 * prune-excluded `RUNNING`, every journaled access is admitted through
 * [access], which touches the header ([Journal.touchWorkflowHeader]) first.
 *
 * Verdicts (D20): a touch finding the header (a [WorkflowHeaderTouch]) means
 * fresh or freshened — continue, and the history is now *observed*; a touch
 * finding no header before anything was observed means a first run (or a
 * headerless legacy run, which the prune never selects) — continue, and the
 * negative verdict is sticky (nothing can be pruned out from under reads that
 * observe absence, so an ordinary first run pays exactly one read touch); a
 * touch finding no header after observation means the journal was pruned
 * mid-replay — the invocation aborts with [WorkflowHistoryPrunedException] and
 * never writes.
 *
 * The admin fence (issue #223, D20's second race): the touch carries the
 * header's monotone `fence`, and the guard anchors it at the invocation's
 * first touch — the header's current fence, or `0` when that touch found no
 * header (a run no admin write has ever addressed must still carry `0`).
 * Every journaled **step write** ([markRunning], [complete], [fail]) is
 * admitted through [admitStepWrite], which re-touches and compares — a header
 * that changed hands (an [AdminWriteOps] kill or retry committed under the
 * invocation, the stale writer a lease expiry leaves behind) aborts with
 * [WorkflowFenceChangedException] and the admin verdict stands. Reads are
 * never fence-checked: a stale read cannot resurrect anything, and the
 * killing write has not happened until a step write would record over it.
 */
internal class ReplayGuard(private val journal: Journal, private val workflowId: WorkflowId) {

    /** True once a touch found the header — this invocation observed the run's history. */
    private var historyObserved = false

    /**
     * True once the guard no longer admits **read** accesses with a touch:
     * either the first successful [Journal.markRunning] committed (the header
     * is now RUNNING — prune-excluded), or the invocation's first touch found
     * no header (a first run — the sticky negative verdict). Step writes are
     * never exempt — each re-touches and compares the fence (issue #223).
     */
    private var ended = false

    /**
     * True once a touch anchored the fence — at the invocation's first touch.
     * A first touch finding no header anchors `0` (below) and never re-adopts:
     * any header appearing afterwards must still carry the anchor, so a kill
     * that created a bumped header under a first run is caught too.
     */
    private var fenceAnchored = false

    /** The fence this invocation anchored at ([Journal.touchWorkflowHeader], issue #223). */
    private var observedFence = 0L

    /** Admits one journaled access — [block] — behind the touch verdict (D20). */
    suspend fun <T> access(block: suspend () -> T): T {
        if (ended) return block()
        val touch = journal.touchWorkflowHeader(workflowId)
        if (touch != null) {
            historyObserved = true
            if (!fenceAnchored) {
                fenceAnchored = true
                observedFence = touch.fence
            }
        } else if (historyObserved) {
            // The header this invocation watched was pruned mid-replay: the
            // history its reads still trust is gone — abort, never write (D20).
            throw WorkflowHistoryPrunedException(workflowId)
        } else {
            // A first run (or headerless legacy run): sticky negative verdict,
            // an ordinary first run pays exactly one read touch — and anchors
            // the fence at 0: no admin write has ever addressed this header.
            fenceAnchored = true
            ended = true
        }
        return block()
    }

    /**
     * Admits one journaled **step write** — [block] — behind the fence check
     * (issue #223): re-touches the header and aborts with
     * [WorkflowFenceChangedException] when its fence no longer matches the
     * anchored one — an [AdminWriteOps] kill or retry committed under this
     * invocation, and the admin verdict stands. Every step write pays the
     * touch; the guard never ends for writes.
     */
    suspend fun <T> admitStepWrite(block: suspend () -> T): T {
        val touch = journal.touchWorkflowHeader(workflowId)
        when {
            touch == null && historyObserved ->
                // Pruned mid-replay (D20): same verdict as a guarded read.
                throw WorkflowHistoryPrunedException(workflowId)
            touch != null && touch.fence != observedFence ->
                // The header changed hands since this invocation first saw it
                // (issue #223): the admin verdict stands, never write over it.
                throw WorkflowFenceChangedException(workflowId)
        }
        return block()
    }

    /**
     * The first successful [Journal.markRunning] makes the header RUNNING and
     * ends the guard for reads (D20) — called by the step driver right after
     * the guarded write commits; idempotent for the retry backoff re-entries.
     * Step writes keep re-touching (issue #223).
     */
    fun endAtMarkRunning() {
        ended = true
    }

    /**
     * Guarded finalization (D20 + #223): admits the host's terminal verdict
     * [write] behind the same touch rule — observed history requires a header
     * to still be there (otherwise the verdict must not resurrect it), and a
     * header whose fence moved since the anchor aborts instead of writing the
     * verdict over the admin's. An invocation that never anchored a fence (a
     * body with no journaled access before the verdict) writes
     * unconditionally — creating a header is the documented issue #60
     * finalization semantics.
     */
    suspend fun admitFinalization(write: suspend () -> Unit) {
        if (fenceAnchored) {
            val touch = journal.touchWorkflowHeader(workflowId)
            if (touch == null) {
                if (historyObserved) throw WorkflowHistoryPrunedException(workflowId)
            } else if (touch.fence != observedFence) {
                throw WorkflowFenceChangedException(workflowId)
            }
        }
        write()
    }
}
