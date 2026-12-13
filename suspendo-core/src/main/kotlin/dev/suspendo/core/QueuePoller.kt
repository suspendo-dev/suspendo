package dev.suspendo.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration as KotlinDuration

/**
 * Journal-backed durable queue poller (design notes, D18) — mirrors [SchedulePoller]'s
 * scan-loop structure, claiming items up to each [QueueSpec.maxConcurrency] lease gate
 * via [QueueJournal.claimNextItem] and executing each claimed item as a normal
 * [Suspendo.workflow] under the deterministic [WorkflowId] `queue:<queueName>:<itemId>`.
 *
 * The invocation boundary owns the run verdict (issue #216, the queue terminal
 * contract): after the item verdict, outside any journaled access, the poller
 * finalizes the run header — [QueueJournal.markWorkflowCompleted] on handler
 * success, [QueueJournal.markWorkflowFailed] on every failure-policy branch —
 * and **never** on a yield, because a parked run is not terminal. The
 * finalization is fence-checked (issue #223 — a killed run stays dead): an
 * admin write that committed under the execution skips the header verdict.
 * Otherwise it is unconditional at the boundary (issue #60 semantics), so a
 * queue run whose handler used no steps gets a header too: every finished
 * queue run becomes terminal and therefore retention-prunable, and the
 * step-journal, timer, signal, and event rows of queue runs no longer
 * accumulate outside the pruner's reach.
 *
 * A failed consumer workflow journals the failure-policy outcome and propagates the
 * exception (issue #106): with the default `maxFailures = 0` the item is marked
 * [QueueItemStatus.FAILED] (unchanged 0.4 behavior); under an opt-in [QueueSpec.maxFailures]
 * cap the item returns to [QueueItemStatus.PENDING] via [QueueJournal.retryItem] (attempt
 * counter incremented, re-claimable after [QueueSpec.retryDelay]) until the cap is exceeded,
 * then dead-letters to terminal [QueueItemStatus.DEAD] via [QueueJournal.deadLetterItem].
 * The deterministic workflow id never changes, so a retried item resumes its journaled
 * workflow — completed steps are skipped, not re-run. Mid-run crashes are re-adopted after
 * [leaseDuration] expires; step retries inside one execution follow D8.
 *
 * A handler that ends in a durable wait (`delayUntil`, `awaitSignal`) parks its
 * item instead of holding its slot (issue #216): the invocation ends with
 * [WorkflowYieldedException], the poller returns the item to
 * [QueueItemStatus.PENDING] via [QueueJournal.parkItem] — **no** attempt
 * increment, **no** [QueueSpec.maxFailures] consultation (a durable wait is not
 * a failure), **no** new status — and releases its [QueueSpec.maxConcurrency]
 * slot, so other items keep processing while the wait is open. The parked item
 * re-claims on [QueueSpec.yieldRetryDelay] (the documented default is 1 s);
 * each replay skips the journaled steps and re-parks while a wait is still
 * open, and the replay that finally runs past the wait completes item and
 * header together at the boundary. The replay-per-interval cost is the
 * documented price of the park; journaled progress never re-executes.
 *
 * Fails fast at construction with [UnsupportedOperationException] if [journal] does not
 * implement [QueueJournal].
 */
// LongParameterList: clock, scanInterval, workerId, and leaseDuration carry production defaults.
@Suppress("LongParameterList")
public class QueuePoller(
    private val journal: Journal,
    private val queues: List<QueueSpec<*>>,
    private val workerId: String = "queue-worker-${UUID.randomUUID()}",
    private val leaseDuration: Duration = Duration.ofSeconds(30),
    private val clock: Clock = Clock.system,
    private val scanInterval: Duration = Duration.ofMillis(200),
) {
    private val queueJournal: QueueJournal = journal as? QueueJournal
        ?: throw UnsupportedOperationException(
            "this journal backend (${journal::class.qualifiedName}) does not implement QueueJournal",
        )

    init {
        require(workerId.isNotBlank()) { "workerId must not be blank" }
        require(!leaseDuration.isNegative && !leaseDuration.isZero) {
            "leaseDuration must be positive, got $leaseDuration"
        }
        require(!scanInterval.isNegative && !scanInterval.isZero) {
            "scanInterval must be positive, got $scanInterval"
        }
        val seen = HashSet<String>(queues.size)
        for (spec in queues) {
            require(seen.add(spec.name)) { "duplicate queue name in QueuePoller: ${spec.name}" }
        }
    }

    /**
     * [QueuePoller] with [leaseDuration] (and optional [scanInterval]) in `kotlin.time.Duration`
     * (design notes, D23): converts and delegates to the primary constructor. [leaseDuration] is
     * required so a call omitting both durations stays unambiguous; a non-finite duration fails
     * fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // mirrors the primary constructor's parameter list
    public constructor(
        journal: Journal,
        queues: List<QueueSpec<*>>,
        workerId: String = "queue-worker-${UUID.randomUUID()}",
        leaseDuration: KotlinDuration,
        clock: Clock = Clock.system,
        scanInterval: KotlinDuration = 200.milliseconds,
    ) : this(
        journal = journal,
        queues = queues,
        workerId = workerId,
        leaseDuration = leaseDuration.toFiniteJavaDuration("leaseDuration"),
        clock = clock,
        scanInterval = scanInterval.toFiniteJavaDuration("scanInterval"),
    )

    /**
     * [QueuePoller] with [scanInterval] in `kotlin.time.Duration` (design notes, D23), keeping
     * the default 30 s lease duration: converts and delegates to the primary constructor; a
     * non-finite [scanInterval] fails fast with [IllegalArgumentException].
     */
    @Suppress("LongParameterList") // mirrors the primary constructor's parameter list
    public constructor(
        journal: Journal,
        queues: List<QueueSpec<*>>,
        workerId: String = "queue-worker-${UUID.randomUUID()}",
        clock: Clock = Clock.system,
        scanInterval: KotlinDuration,
    ) : this(
        journal = journal,
        queues = queues,
        workerId = workerId,
        clock = clock,
        scanInterval = scanInterval.toFiniteJavaDuration("scanInterval"),
    )

    /**
     * Runs the scan loop in [scope]: one immediate [pollOnce], then a scan every
     * [scanInterval]. A non-cancellation failure of a scan is delivered to [scope]'s
     * [CoroutineExceptionHandler] and the loop keeps scanning (issue #174) — one
     * failing queue item or a database blip never stops the poller. In a scope
     * without a handler the job fails exactly as before. Cancel the returned [Job]
     * to stop the poller ([CancellationException] always propagates).
     */
    public fun start(scope: CoroutineScope): Job = scope.launchScanLoop(scanInterval) { pollOnce() }

    /**
     * One scan across all registered [queues]: drains claimable items up to each queue's
     * [QueueSpec.maxConcurrency] and executes each claimed item via [executeClaimed].
     * Returns all items claimed during this scan.
     */
    public suspend fun pollOnce(): List<QueueItemRecord> {
        val claimed = mutableListOf<QueueItemRecord>()
        for (spec in queues) {
            while (true) {
                val item = queueJournal.claimNextItem(
                    queueName = spec.name,
                    maxConcurrency = spec.maxConcurrency,
                    workerId = workerId,
                    leaseDuration = leaseDuration,
                    maxLaunchesPerSecond = spec.maxLaunchesPerSecond,
                ) ?: break
                claimed.add(item)
                executeClaimed(spec, item)
            }
        }
        return claimed
    }

    /**
     * Runs one already-claimed [item] inside [Suspendo.workflow] using [spec]'s codec and
     * handler, then journals the terminal contract (issue #216): the item outcome first —
     * [QueueItemStatus.COMPLETED] on success; on an unhandled failure [QueueItemStatus.FAILED]
     * (no cap), a capped retry back to [QueueItemStatus.PENDING], or terminal
     * [QueueItemStatus.DEAD] once [QueueSpec.maxFailures] attempts are exceeded (issue
     * #106); a yield parks the item PENDING via [QueueJournal.parkItem] with the attempt
     * budget untouched. Then, outside any journaled access and only for the non-yield
     * verdicts, the run header — [QueueJournal.markWorkflowCompleted] on success,
     * [QueueJournal.markWorkflowFailed] on failure; never on a parked run. The header
     * verdict is fence-checked (issue #223 — the run-level analogue of the engine's
     * guarded step writes): the fence is observed through
     * [Journal.touchWorkflowHeader] before the handler runs and re-checked at the
     * boundary, and a mismatch — an admin write committed under this execution — skips
     * the header verdict, so a killed run's FAILED verdict is never overwritten by the
     * stale completion of the handler it killed. The item verdict always commits: the
     * fence arbitrates the run header only. The failure is
     * rethrown in every failure branch so the calling scan aborts — the retried item
     * is re-claimed by a later scan, never hot-looped inside one (a parked item cannot
     * hot-loop the scan either: its [QueueSpec.yieldRetryDelay] gate keeps it
     * unclaimable until the next scan).
     */
    public suspend fun <T> executeClaimed(spec: QueueSpec<T>, item: QueueItemRecord) {
        // The fence observation at the execution boundary (issue #223): a
        // headerless run anchors at 0 — no admin write has ever addressed it —
        // so a kill that creates a bumped header under a step-less handler is
        // caught by the boundary comparison below.
        val observedFence = journal.touchWorkflowHeader(item.workflowId)?.fence ?: 0L
        val outcome = runCatching {
            @Suppress("UNCHECKED_CAST")
            val payload: T = if (item.payload == null) {
                null as T
            } else {
                spec.codec.decode(item.payload, spec.serializer)
            }
            Suspendo.workflow(item.workflowId, journal, clock) {
                spec.handler(this, payload)
            }
        }
        outcome.fold(
            onSuccess = {
                queueJournal.completeItem(item.itemId)
                admitBoundaryVerdict(observedFence, item.workflowId) { queueJournal.markWorkflowCompleted(item.workflowId) }
            },
            onFailure = { cause ->
                when (cause) {
                    is WorkflowYieldedException -> queueJournal.parkItem(item.itemId, spec.yieldRetryDelay)
                    is CancellationException -> throw cause
                    else -> {
                        journalFailurePolicyOutcome(spec, item)
                        admitBoundaryVerdict(observedFence, item.workflowId) { queueJournal.markWorkflowFailed(item.workflowId) }
                        throw cause
                    }
                }
            },
        )
    }

    /**
     * The boundary half of the admin fence (issue #223): re-touches the run
     * header and admits [write] — the [QueueJournal] verdict upsert — only when
     * the fence still matches the observation taken before the handler ran; a
     * mismatch (an admin kill or retry committed under this execution) skips
     * the write, the admin verdict stands. A headerless run compares against 0,
     * matching the pre-execution observation rule.
     */
    private suspend fun admitBoundaryVerdict(observedFence: Long, workflowId: WorkflowId, write: suspend () -> Unit) {
        val currentFence = journal.touchWorkflowHeader(workflowId)?.fence ?: 0L
        if (currentFence == observedFence) write()
    }

    /** Applies [spec]'s failure policy to a failed execution of [item] (issue #106). */
    private suspend fun journalFailurePolicyOutcome(spec: QueueSpec<*>, item: QueueItemRecord) {
        val attempts = item.attempts + 1
        when {
            spec.maxFailures <= 0 -> queueJournal.failItem(item.itemId)
            attempts > spec.maxFailures -> queueJournal.deadLetterItem(item.itemId)
            else -> queueJournal.retryItem(item.itemId, spec.retryDelay)
        }
    }
}
