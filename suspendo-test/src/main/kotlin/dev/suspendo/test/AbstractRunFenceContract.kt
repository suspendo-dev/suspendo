package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowFenceChangedException
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared Kotest contract pinning the admin-verdict fence (issue #223 — the
 * kill-vs-stale-writer race, D20's second race) on every backend: an
 * [`AdminWriteOps`](dev.suspendo.core.AdminWriteOps) write (or the backend's seam bump, for lease-less backends
 * that carry no admin surface) moves the run header's monotone `fence`, and
 * the engine's guarded access fences every writer that anchored before the
 * move —
 *
 * 1. a stale invocation (one that observed the run before the admin write)
 *    aborts typed ([WorkflowFenceChangedException]) at its next journaled
 *    step write and never writes — the killed run stays dead;
 * 2. a fresh invocation anchors at the moved fence and runs — the fence
 *    arbitrates stale writers only;
 * 3. kill-then-reopen fences the pre-kill invocation **and** the freshly
 *    reopened run still accepts a clean adoption — the fence distinguishes
 *    the legitimate reopen from stale resurrection;
 * 4. the queue poller's boundary header verdict (issue #216's
 *    `markWorkflowCompleted`/`markWorkflowFailed`) is the run-level analogue:
 *    a fence move under the execution skips the header verdict, so a killed
 *    run's FAILED verdict is never overwritten by the stale completion of the
 *    handler it killed. The item verdict always commits.
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is
 * unavailable, e.g. Docker absent), [moveFence] — one admin write applied to
 * the run (the real `AdminWriteOps.kill` where the backend has one, otherwise
 * the backend's fence-bump seam) — and [reopenRun] — the legitimate reopen
 * (the real `AdminWriteOps.retry`, otherwise the same seam).
 */
public abstract class AbstractRunFenceContract(
    private val newJournal: () -> Journal?,
    private val moveFence: suspend (Journal, WorkflowId) -> Unit,
    private val reopenRun: suspend (Journal, WorkflowId) -> Unit,
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("a stale invocation aborts typed at its next step write and never writes") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("fence-stale-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedFailedRun(journal, wf, counts)
                var staleBodyRan = false

                val abort = coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val stale = async {
                        runCatching {
                            Suspendo.workflow(wf, ParkedBeforeFenceTouch(journal, parked, release, parkOnTouchNumber = 2)) {
                                step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                                step("b") {
                                    staleBodyRan = true
                                    counts.b.incrementAndGet()
                                    """{"b":"resurrected"}"""
                                }
                            }
                        }
                    }
                    // Parked between the anchoring touch and the next guarded
                    // access — the stale-writer window. No locks, no transaction,
                    // no sleeps: the fence moves while the invocation is parked.
                    parked.await()
                    moveFence(journal, wf)
                    release.complete(Unit)
                    stale.await().exceptionOrNull()
                }

                abort.shouldBeInstanceOf<WorkflowFenceChangedException>()
                abort.workflowId shouldBe wf
                staleBodyRan shouldBe false
                // The stale completion never landed: the run's own verdict stands.
                journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Failed>()
                journal.touchWorkflowHeader(wf).shouldNotBeNull()
            }

            test("a fresh invocation anchors at the moved fence and runs") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("fence-fresh-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedFailedRun(journal, wf, counts)

                moveFence(journal, wf)

                Suspendo.workflow(wf, journal) {
                    step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                    step("b") { counts.b.incrementAndGet(); """{"b":2}""" }
                }
                journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
                counts.a.get() shouldBe 1 // the seeded completion is never re-executed
                counts.b.get() shouldBe 2 // the seeded failure re-executed exactly once
            }

            test("kill then reopen: the pre-kill invocation stays fenced, the reopened run adopts") {
                val journal = checkNotNull(newJournal())
                val wf = WorkflowId("fence-reopen-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                seedFailedRun(journal, wf, counts)
                var staleBodyRan = false

                val abort = coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val stale = async {
                        runCatching {
                            Suspendo.workflow(wf, ParkedBeforeFenceTouch(journal, parked, release, parkOnTouchNumber = 2)) {
                                step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                                step("b") {
                                    staleBodyRan = true
                                    counts.b.incrementAndGet()
                                    """{"b":"resurrected"}"""
                                }
                            }
                        }
                    }
                    parked.await()
                    // Both writes bump (issue #223: retry bumps so a pre-retry
                    // stale writer cannot write into a freshly reopened run).
                    moveFence(journal, wf)
                    reopenRun(journal, wf)
                    release.complete(Unit)
                    stale.await().exceptionOrNull()
                }

                abort.shouldBeInstanceOf<WorkflowFenceChangedException>()
                staleBodyRan shouldBe false

                // A clean adoption after the reopen works — the legitimate path back.
                Suspendo.workflow(wf, journal) {
                    step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                    step("b") { counts.b.incrementAndGet(); """{"b":"recovered"}""" }
                }
                journal.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
            }

            test("a fence move under the execution skips the queue poller's boundary header verdict") {
                val journal = checkNotNull(newJournal())
                val counting = BoundaryCountingJournal(journal)
                val q = "fence-boundary-${UUID.randomUUID()}"
                Suspendo.enqueue(journal, q, "work").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val item = checkNotNull(
                    (journal as QueueJournal).claimNextItem(q, maxConcurrency = 1, workerId = "w", leaseDuration = Duration.ofSeconds(30)),
                )
                val wf = item.workflowId
                // A step-less handler: the boundary observation anchors through
                // the seeded header, and the run is admin-addressable (the
                // #216 header fallback) for the fence to move under it.
                (journal as QueueJournal).markWorkflowFailed(wf)

                val handlerStarted = CompletableDeferred<Unit>()
                val releaseHandler = CompletableDeferred<Unit>()
                val spec = QueueSpec<String>(q, maxConcurrency = 1) {
                    handlerStarted.complete(Unit)
                    releaseHandler.await()
                }
                val poller = QueuePoller(journal = counting, queues = listOf(spec))

                coroutineScope {
                    val execution = async { poller.executeClaimed(spec, item) }
                    handlerStarted.await() // the boundary observation already anchored
                    moveFence(journal, wf)
                    releaseHandler.complete(Unit)
                    execution.await() // the handler succeeds — the boundary decides
                }

                // The header verdict was fenced off (the admin verdict stands);
                counting.boundaryHeaderWrites.get() shouldBe 0
                // the item verdict committed normally (the fence arbitrates the
                // run header only).
                (journal as QueueJournal).getQueueItem(item.itemId)?.status shouldBe QueueItemStatus.COMPLETED
            }
        }
    }

    /**
     * Seeds one quiescent failed run under [wf] through the engine: step a
     * completes, step b fails (single attempt — the invocation rethrows), no
     * live lease — the ordinary shape an admin write addresses.
     */
    private suspend fun seedFailedRun(journal: Journal, wf: WorkflowId, counts: InvocationCounts) {
        val failure = runCatching {
            Suspendo.workflow(wf, journal) {
                step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                step("b") { counts.b.incrementAndGet(); error("boom") }
            }
        }
        failure.exceptionOrNull().shouldBeInstanceOf<IllegalStateException>()
        // Finalize the header FAILED — the explicit terminal lever — so the
        // admin write has a verdict-bearing header to bump and the stale
        // invocation's first touch has a fence to anchor.
        (journal as dev.suspendo.core.ScheduleJournal).finishScheduledRun(wf, completed = false)
    }

    /** Per-body invocation counters — the double-execution observables of this contract. */
    private class InvocationCounts {
        val a = AtomicInteger(0)
        val b = AtomicInteger(0)
    }
}

/**
 * The race seam (the run-start-vs-prune contract's construction): parks the
 * replayed invocation **before** the [parkOnTouchNumber]-th guarded touch
 * delegates — the first touch already anchored the fence — so the admin write
 * commits while the invocation holds no locks and no transaction.
 */
private class ParkedBeforeFenceTouch(
    private val delegate: Journal,
    private val parked: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
    private val parkOnTouchNumber: Int,
) : Journal by delegate {

    private var touchCount = 0

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touchCount++
        if (touchCount == parkOnTouchNumber) {
            parked.complete(Unit)
            release.await()
        }
        return delegate.touchWorkflowHeader(workflowId)
    }
}

/**
 * Counts the [dev.suspendo.core.QueueJournal] boundary header verdicts around a
 * delegating journal — the fenced-boundary observables of the contract.
 */
private class BoundaryCountingJournal(
    private val delegate: Journal,
) : Journal by delegate, QueueJournal by (delegate as QueueJournal) {

    val boundaryHeaderWrites = AtomicInteger(0)

    override suspend fun markWorkflowCompleted(workflowId: WorkflowId) {
        boundaryHeaderWrites.incrementAndGet()
        (delegate as QueueJournal).markWorkflowCompleted(workflowId)
    }

    override suspend fun markWorkflowFailed(workflowId: WorkflowId) {
        boundaryHeaderWrites.incrementAndGet()
        (delegate as QueueJournal).markWorkflowFailed(workflowId)
    }
}
