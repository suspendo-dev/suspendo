package dev.suspendo.test

import dev.suspendo.core.Clock
import dev.suspendo.core.Journal
import dev.suspendo.core.RetryPolicy
import dev.suspendo.core.SideEffectRecoveryPolicy
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration as KotlinDuration

/**
 * Internal crash signal: [TestWorkflowEngine.simulateCrash] throws it through
 * the in-flight workflow so the body aborts mid-run, then [TestWorkflowEngine]
 * replays the body on a fresh incarnation, exactly like a post-crash worker
 * re-executing the workflow function.
 */
internal class SimulatedCrashException :
    RuntimeException("simulated process crash — the journal survives, the engine state does not")

/**
 * Thrown by [TestWorkflowEngine.runWorkflow] when the workflow body keeps
 * calling [TestWorkflowEngine.simulateCrash] beyond the replay budget —
 * that is a crash loop, not a crash.
 */
public class WorkflowReplayExhaustedException(
    public val workflowId: WorkflowId,
    public val maxReplays: Int,
) : RuntimeException("workflow $workflowId crashed more than $maxReplays times without completing")

/**
 * In-memory workflow engine for tests. Implements the M1 step semantics
 * (design notes D2) directly over a [Journal] until the full engine
 * (issue #1) lands; `runWorkflow` / `simulateCrash` stay the stable entry
 * points the testkit guarantees.
 *
 * Semantics:
 * - `step(name) { block }` looks up `(workflowId, name)` in the journal: a
 *   Completed record returns the recorded payload *without running the
 *   block*; otherwise the block runs, the result is journaled and returned;
 *   a throwing block journals Failed and propagates the original exception.
 *   Replaying a step that was in flight at crash time re-executes the block
 *   — step bodies must be idempotent.
 * - `simulateCrash()` discards all process state (the memo cache and the
 *   current incarnation) while keeping the journal. Called inside a running
 *   workflow it aborts and replays the body from the top; between runs it
 *   only resets the engine.
 * - Workflow bodies run on a virtual-time scheduler ([runTest]): `delay()`
 *   inside steps never sleeps for real. For the *engine's* notion of time
 *   inject a [VirtualClock] — `delay` moves the coroutine scheduler,
 *   `VirtualClock.advanceBy` moves the clock.
 *
 * Step results are String payloads in M1 — they round-trip through the
 * journal without a codec. Typed results arrive with the payload contract
 * (issue #2); the testkit tracks that contract instead of preempting it.
 */
public class TestWorkflowEngine(
    public val journal: Journal = InMemoryJournal(),
    public val clock: Clock = Clock.system,
    public val maxReplays: Int = DEFAULT_MAX_REPLAYS,
) {

    internal val memo = ConcurrentHashMap<StepRef, String>()

    private val runInFlight = AtomicBoolean(false)

    /**
     * Simulates a process crash: the journal is kept, every piece of
     * engine/process state (memoized results, the current incarnation) is
     * discarded and rebuilt on the next run. Inside a running workflow the
     * call aborts the body mid-run and triggers the replay loop, so a step
     * that was in flight at crash time re-executes on replay.
     */
    public fun simulateCrash() {
        memo.clear()
        if (runInFlight.get()) throw SimulatedCrashException()
    }

    /**
     * Runs a workflow body on a fresh engine incarnation, replaying it after
     * every simulated crash until it completes without crashing (bounded by
     * [maxReplays]). Because the journal is the only thing that survives a
     * crash, replay exercises the real skip/re-execute semantics: completed
     * steps return their recorded payload, in-flight steps re-run their block.
     */
    public fun <T> runWorkflow(workflowId: WorkflowId, body: suspend WorkflowRun.() -> T): T {
        val run = WorkflowRun(this, workflowId)
        var replaysLeft = maxReplays
        while (true) {
            val outcome = attemptRun(run, body)
            if (outcome != null) return outcome.getOrThrow()
            if (replaysLeft == 0) throw WorkflowReplayExhaustedException(workflowId, maxReplays)
            replaysLeft--
        }
    }

    /** One incarnation of the workflow body; `null` means "crashed, replay". */
    private fun <T> attemptRun(run: WorkflowRun, body: suspend WorkflowRun.() -> T): Result<T>? {
        runInFlight.set(true)
        try {
            var result: Result<T>? = null
            runTest { result = Result.success(body(run)) }
            return requireNotNull(result) { "workflow body completed without recording a result" }
        } catch (ignoredCrash: SimulatedCrashException) {
            // not swallowed: the crash drives the replay loop in runWorkflow
            return null
        } finally {
            runInFlight.set(false)
        }
    }

    public companion object {
        private const val DEFAULT_MAX_REPLAYS: Int = 10
    }
}

/**
 * The receiver of a [TestWorkflowEngine.runWorkflow] body: one run of one
 * workflow. Steps are executed against the engine's [Journal] with the D2
 * semantics documented there.
 */
public class WorkflowRun internal constructor(
    private val engine: TestWorkflowEngine,
    public val workflowId: WorkflowId,
) {

    /** The engine's [Clock] — the time source this run reads. */
    public val clock: Clock get() = engine.clock

    /**
     * Simulates a process crash from inside the workflow body (see
     * [TestWorkflowEngine.simulateCrash] for the semantics).
     */
    public fun simulateCrash(): Unit = engine.simulateCrash()

    /**
     * Runs or replays one step (design notes D2 — the same matrix as the
     * step engine). On first execution the block runs and its String result
     * is journaled; a Completed record returns the recorded payload
     * *without running the block*, while a step that was in flight or
     * recorded Failed at crash time re-executes (Failed is not terminal —
     * retry policy is issue #3). A block that throws journals Failed and
     * propagates unchanged; a cancelled step propagates without journaling.
     */
    public suspend fun step(name: String, block: suspend () -> String): String {
        val ref = StepRef(workflowId, name)
        engine.memo[ref]?.let { return it }
        val recorded = engine.journal.lookup(ref)
        if (recorded is StepOutcome.Completed) {
            return recorded.payload ?: error("completed step $ref has no payload to restore on replay")
        }
        return runAndRecord(ref, block)
    }

    private suspend fun runAndRecord(ref: StepRef, block: suspend () -> String): String {
        engine.journal.markRunning(ref)
        return try {
            val payload = block()
            engine.journal.complete(ref, StepOutcome.Completed(payload))
            engine.memo[ref] = payload
            payload
        } catch (cause: Throwable) {
            // a crash in flight leaves no durable outcome — the block re-runs on replay;
            // an unfinished (cancelled) step is not a failed step — nothing is journaled
            if (cause is SimulatedCrashException || cause is CancellationException) throw cause
            engine.journal.fail(ref, StepOutcome.Failed(cause.message, retryable = false))
            throw cause
        }
    }

    /**
     * Runs or replays one write-ahead side effect (design notes D12) through the real
     * [Suspendo.workflow] engine so [simulateCrash] inside [block] leaves the persisted
     * intent in [TestWorkflowEngine.journal] and triggers replay on a fresh incarnation.
     * `isOutcomeKnownFailed` mirrors [dev.suspendo.core.WorkflowContext.sideEffect] (issue #290).
     */
    // LongParameterList: mirrors WorkflowContext.sideEffect so test workflows share the exact API shape.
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
    ): String? = try {
        Suspendo.workflow(workflowId, engine.journal, engine.clock) {
            sideEffect(name, idempotencyKey, onUnknownOutcome, timeout, retry, maxKeyAge, isOutcomeKnownFailed) { persistedKey ->
                try {
                    block(persistedKey)
                } catch (crash: SimulatedCrashException) {
                    // D9: exit the engine without wrapping or retrying so replay sees INTENT_RECORDED.
                    throw CrashAbortException(crash)
                }
            }
        }
    } catch (aborted: CrashAbortException) {
        throw aborted.crash
    }
}

private class CrashAbortException(val crash: SimulatedCrashException) :
    CancellationException("simulated crash aborting in-flight side effect")
