package dev.suspendo.test

import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/**
 * Shared Kotest contract for the queue terminal contract (design notes, D18;
 * issue #216): every finished queue run leaves BOTH the item and the run
 * header terminal — the poller's invocation boundary finalizes the header
 * (COMPLETED on success, FAILED on every failure-policy branch, never on a
 * yield), and a handler that ends in a durable wait parks its item PENDING
 * (no attempt increment, no failure-policy consultation, no concurrency slot)
 * until the wait resolves and a replay closes item and header together. The
 * retention consequence is pinned on every backend: a finished queue run —
 * with steps or without — is prunable, and pruning removes its item with the
 * rest of its history.
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is
 * unavailable, e.g. Docker absent), [pollerClock] (the engine clock the
 * `QueuePoller` passes to the workflow invocations — the same clock the
 * journal's lease gates read on the embedded backends), [advanceTime] (the
 * backend way to move every queue gate and the engine clock forward without a
 * real sleep), [ageHeaders] (the D20 aging seam — the backend way to make
 * header writes older than a duration as judged by the backend's own clock),
 * [finalizeRun] (the operator's kill — the real `AdminWriteOps.kill` where the
 * backend carries one, otherwise the kill seam: the header verdict plus the
 * parked-item dead-letter derivation, issue #245), and [reopenRun] (the
 * operator's retry — the real `AdminWriteOps.retry` where the backend carries
 * one, otherwise the reopen seam: the header reopen plus the derived item's
 * FAILED/DEAD requeue, the #216 requeue arm).
 */
// LongParameterList: the contract's seam list — newJournal plus the four
// backend-supplied seams (the clock, lease aging, header aging, and since
// issue #242 the kill/retry pair the backend drives for the shared cases).
// LargeClass: the shared cases are one flat spec body per backend matrix —
// splitting them would scatter the queue terminal contract's scenarios.
@Suppress("LongParameterList", "LargeClass")
public abstract class AbstractQueueLifecycleContract(
    private val newJournal: () -> Journal?,
    private val pollerClock: () -> Clock = { Clock.system },
    private val advanceTime: suspend (Duration) -> Unit = { kotlinx.coroutines.delay(it.toMillis()) },
    private val ageHeaders: suspend (Collection<WorkflowId>, Duration) -> Unit,
    private val finalizeRun: suspend (Journal, WorkflowId) -> Unit,
    private val reopenRun: suspend (Journal, WorkflowId) -> Unit,
) : FunSpec() {

    init {
        if (newJournal() != null) {
            val retention = Duration.ofHours(24)

            test("successful queue run with steps: item COMPLETED and header terminal and prunable") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-ok-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                            step("handle") { payload.uppercase() }
                        },
                    ),
                    clock = pollerClock(),
                )

                poller.pollOnce()

                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                val pruned = Suspendo.prune(journal, retention, batchSize = 10)
                pruned.prunedRuns shouldBe 1
                pruned.stepsDeleted shouldBe 1
                pruned.queueItemsDeleted shouldBe 1
                items.listQueueItems(q).shouldBeEmpty()
            }

            test("step-less successful queue run still gets a terminal header and is prunable") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-bare-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "a").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(QueueSpec<String>(q, maxConcurrency = 1) { /* no journaled steps */ }),
                    clock = pollerClock(),
                )

                poller.pollOnce()

                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                val pruned = Suspendo.prune(journal, retention, batchSize = 10)
                pruned.prunedRuns shouldBe 1
                pruned.stepsDeleted shouldBe 0
                pruned.queueItemsDeleted shouldBe 1
                items.listQueueItems(q).shouldBeEmpty()
            }

            test("failed queue run: item FAILED and header FAILED and prunable") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-fail-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "bad").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(QueueSpec<String>(q, maxConcurrency = 1) { error("boom") }),
                    clock = pollerClock(),
                )

                shouldThrow<IllegalStateException> { poller.pollOnce() }

                items.listQueueItems(q, QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                Suspendo.prune(journal, retention, batchSize = 10).prunedRuns shouldBe 1
            }

            test("capped failure: item re-enters PENDING with attempts+1 while the header finalizes FAILED") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-cap-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 2, retryDelay = Duration.ZERO) {
                            error("boom")
                        },
                    ),
                    clock = pollerClock(),
                )

                shouldThrow<IllegalStateException> { poller.pollOnce() }

                val pending = items.listQueueItems(q, QueueItemStatus.PENDING).single()
                pending.itemId shouldBe r1.itemId
                pending.attempts shouldBe 1
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                val pruned = Suspendo.prune(journal, retention, batchSize = 10)
                pruned.prunedRuns shouldBe 1
                pruned.queueItemsDeleted shouldBe 1
            }

            test("dead-lettered run finalizes the header FAILED and is prunable") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-dead-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) {
                            error("boom")
                        },
                    ),
                    clock = pollerClock(),
                )

                shouldThrow<IllegalStateException> { poller.pollOnce() }
                shouldThrow<IllegalStateException> { poller.pollOnce() }

                items.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                Suspendo.prune(journal, retention, batchSize = 10).prunedRuns shouldBe 1
            }

            test("yield parks the item PENDING, keeps attempts at zero, and frees the slot (starvation scenario)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-yield-${UUID.randomUUID()}"
                val yielding = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val plain = Suspendo.enqueue(journal, q, "plain").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                            if (payload == "waiter") {
                                step("before-wait") { "started" }
                                delayUntil("wait", Duration.ofSeconds(30))
                            } else {
                                step("handle") { payload }
                            }
                        },
                    ),
                    clock = pollerClock(),
                )

                // One scan: the yielding item parks (slot freed), the second item
                // processes in the same scan — the lease-expiry starvation cycle is gone.
                val claimed = poller.pollOnce()

                claimed.map { it.itemId } shouldBe listOf(yielding.itemId, plain.itemId)
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(yielding.itemId)
                items.getQueueItem(yielding.itemId).shouldNotBeNull().attempts shouldBe 0
                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(plain.itemId)
                items.listQueueItems(q, QueueItemStatus.RUNNING).shouldBeEmpty()
            }

            test("parked item re-claims only after the yield-park cadence (the documented 1 s default)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-gate-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 4) {
                            delayUntil("wait", Duration.ofHours(1))
                        },
                    ),
                    clock = pollerClock(),
                )

                poller.pollOnce()
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

                // Half the cadence: still gated — the parked item is not claimable.
                advanceTime(Duration.ofMillis(500))
                items.claimNextItem(q, maxConcurrency = 4, workerId = "w", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()

                // Past the cadence: the parked item re-claims with its budget untouched.
                advanceTime(Duration.ofMillis(600))
                val reclaimed = items
                    .claimNextItem(q, maxConcurrency = 4, workerId = "w", leaseDuration = Duration.ofSeconds(30))
                    .shouldNotBeNull()
                reclaimed.itemId shouldBe r1.itemId
                reclaimed.attempts shouldBe 0
            }

            test("yielded run whose wait resolves: replay completes item and header together") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-resolve-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) {
                            step("before-wait") { "started" }
                            delayUntil("wait", Duration.ofMillis(300))
                            step("after-wait") { "done" }
                        },
                    ),
                    clock = pollerClock(),
                )

                // First scan: the handler yields at the timer; the item parks.
                poller.pollOnce()
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

                // Both gates pass (timer deadline and park cadence): the replay
                // consumes the fired timer, runs to completion, and the boundary
                // closes item and header together.
                advanceTime(Duration.ofSeconds(2))
                poller.pollOnce()

                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
                journal
                    .lookup(StepRef(r1.workflowId, "after-wait"))
                    .shouldBeInstanceOf<StepOutcome.Completed>()
                    .payload shouldBe "done"
                ageHeaders(listOf(r1.workflowId), retention)
                Suspendo.countPrunable(journal, retention) shouldBe 1
                Suspendo.prune(journal, retention, batchSize = 10).prunedRuns shouldBe 1
            }

            test("a durable wait never consults the failure policy: maxFailures=0 parks, never fails") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-nofail-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 0) {
                            delayUntil("wait", Duration.ofMillis(100))
                        },
                    ),
                    clock = pollerClock(),
                )

                // The yield branch returns normally — no exception, no failure verdict.
                poller.pollOnce()
                poller.pollOnce()

                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)
                items.listQueueItems(q, QueueItemStatus.FAILED).shouldBeEmpty()
                items.listQueueItems(q, QueueItemStatus.DEAD).shouldBeEmpty()
                items.getQueueItem(r1.itemId).shouldNotBeNull().attempts shouldBe 0
            }

            test("a killed queue run's item is never re-claimed once its lease expires (issue #242)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-kill-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "killed").shouldBeInstanceOf<EnqueueResult.Accepted>()
                // The crashed-worker analogue: item claimed (RUNNING, live lease), the run's
                // header comes into existence, the worker disappears mid-run.
                items
                    .claimNextItem(q, maxConcurrency = 1, workerId = "crashed-w", leaseDuration = Duration.ofSeconds(30))
                    .shouldNotBeNull()
                Suspendo.workflow(r1.workflowId, journal, pollerClock()) { step("start") { "started" } }
                finalizeRun(journal, r1.workflowId) // the kill: header FAILED, the item row stays RUNNING

                // Past the lease the item would be adoptable — but for the terminal header.
                advanceTime(Duration.ofSeconds(31))
                items.claimNextItem(q, maxConcurrency = 1, workerId = "w", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
                items.listQueueItems(q, QueueItemStatus.RUNNING).map { it.itemId } shouldBe listOf(r1.itemId)
            }

            test("kill then retry requeues the item and the replay completes (issue #242)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-killretry-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "flaky").shouldBeInstanceOf<EnqueueResult.Accepted>()
                items
                    .claimNextItem(q, maxConcurrency = 1, workerId = "crashed-w", leaseDuration = Duration.ofSeconds(30))
                    .shouldNotBeNull()
                Suspendo.workflow(r1.workflowId, journal, pollerClock()) { step("start") { "started" } }
                finalizeRun(journal, r1.workflowId)
                advanceTime(Duration.ofSeconds(31))

                // The kill holds: the item is unclaimable until the operator's retry.
                items.claimNextItem(q, maxConcurrency = 1, workerId = "w", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
                reopenRun(journal, r1.workflowId)

                // The retry's lever is the only way back: the item re-claims and the replay
                // completes item and header together (the completed step skips).
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                            step("start") { payload.uppercase() }
                            step("finish") { "done" }
                        },
                    ),
                    clock = pollerClock(),
                )
                poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)
                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
                items.listQueueItems(q, QueueItemStatus.RUNNING).shouldBeEmpty()
            }

            test("a run killed while its item is parked dead-letters the parked item (issue #245)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-killpark-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) {
                            step("before-wait") { "started" }
                            delayUntil("wait", Duration.ofHours(1))
                        },
                    ),
                    clock = pollerClock(),
                )

                // The handler yields at the timer; the item parks PENDING under
                // the still-RUNNING header, the park cadence its only gate.
                poller.pollOnce()
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

                // The park cadence expires (the #186 aging): the parked item is
                // re-claimable again — exactly the zombie loop a kill must not leave.
                advanceTime(Duration.ofSeconds(2))
                finalizeRun(journal, r1.workflowId) // the kill

                // The kill dead-letters the parked item: terminal, unclaimable from
                // either claim arm, visible in the operator surface.
                items.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
                items.claimNextItem(q, maxConcurrency = 1, workerId = "w", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
            }

            test("retry after a parked-kill requeues the dead item and the replay completes (issue #245)") {
                val journal = checkNotNull(newJournal())
                val items = journal as QueueJournal
                val q = "life-killparkretry-${UUID.randomUUID()}"
                val r1 = Suspendo.enqueue(journal, q, "waiter").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val poller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>(q, maxConcurrency = 1) {
                            step("before-wait") { "started" }
                            delayUntil("wait", Duration.ofMillis(300))
                            step("after-wait") { "done" }
                        },
                    ),
                    clock = pollerClock(),
                )

                // The handler yields at the timer; the item parks PENDING.
                poller.pollOnce()
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

                // The park cadence expires (and the wait's timer comes due); the
                // kill dead-letters the parked item.
                advanceTime(Duration.ofSeconds(2))
                finalizeRun(journal, r1.workflowId)
                items.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)

                // The operator's undo: the retry's requeue arm re-admits the DEAD item.
                reopenRun(journal, r1.workflowId)
                items.listQueueItems(q, QueueItemStatus.PENDING).map { it.itemId } shouldBe listOf(r1.itemId)

                // The replay consumes the fired timer, runs past the wait, and
                // closes item and header together.
                poller.pollOnce().map { it.itemId } shouldBe listOf(r1.itemId)
                items.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(r1.itemId)
                journal
                    .lookup(StepRef(r1.workflowId, "after-wait"))
                    .shouldBeInstanceOf<StepOutcome.Completed>()
                    .payload shouldBe "done"
            }
        }
    }
}
