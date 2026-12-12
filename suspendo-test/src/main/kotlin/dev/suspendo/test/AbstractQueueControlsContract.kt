package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemRefusedException
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.Suspendo
import dev.suspendo.core.queueWorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/**
 * Shared Kotest contract for the D22 queue controls (design notes, D22; issue #167):
 * enqueue-time priority, the dispatch rate gate over the claimed_at trailing window,
 * and atomic bounded-depth rejection. Every [QueueJournal] backend must satisfy it —
 * subclasses supply [newJournal] (returning `null` when the backend is unavailable,
 * e.g. Docker absent) and an optional [advanceTime] hook for clock-window tests.
 */
public abstract class AbstractQueueControlsContract(
    private val newJournal: () -> QueueJournal?,
    private val advanceTime: suspend (Duration) -> Unit = { kotlinx.coroutines.delay(it.toMillis()) },
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("higher-priority items are claimed first (D22 claim order, issue #167)") {
                val journal = checkNotNull(newJournal())
                val q = "priority-${UUID.randomUUID()}"
                val low = journal.enqueue(q, """{"p":0}""", priority = 0).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val high = journal.enqueue(q, """{"p":5}""", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val mid = journal.enqueue(q, """{"p":3}""", priority = 3).shouldBeInstanceOf<EnqueueResult.Accepted>()
                // enqueued last but carrying the highest priority: still claimed first
                val highest = journal.enqueue(q, """{"p":7}""", priority = 7).shouldBeInstanceOf<EnqueueResult.Accepted>()

                val claimed = mutableListOf<QueueItemId>()
                repeat(4) {
                    val item = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    item.shouldNotBeNull()
                    claimed.add(item.itemId)
                    journal.completeItem(item.itemId)
                }
                claimed shouldBe listOf(highest.itemId, high.itemId, mid.itemId, low.itemId)
            }

            test("all-zero priorities keep the exact pre-D22 FIFO claim order and the listQueueItems insert order") {
                val journal = checkNotNull(newJournal())
                val q = "priority-zero-${UUID.randomUUID()}"
                val ids = (1..3).map { n ->
                    journal.enqueue(q, """{"z":$n}""").shouldBeInstanceOf<EnqueueResult.Accepted>().itemId
                }

                // claim order: exact issue-#136 FIFO (updated_at ASC, fresh-first, item_id ASC)
                // — the default 0 degenerates the D22 order to the untouched contract
                val claimed = mutableListOf<QueueItemId>()
                repeat(3) {
                    val item = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    item.shouldNotBeNull()
                    claimed.add(item.itemId)
                    journal.completeItem(item.itemId)
                }
                claimed shouldBe ids

                // listing order stays insert-ordered even when dispatch is prioritized
                val mixed = "priority-listing-${UUID.randomUUID()}"
                val first = journal.enqueue(mixed, """{"m":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val second = journal.enqueue(mixed, """{"m":2}""", priority = 9).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val third = journal.enqueue(mixed, """{"m":3}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.listQueueItems(mixed).map { it.itemId } shouldBe listOf(first.itemId, second.itemId, third.itemId)
            }

            test("priority survives retryItem: the retried item re-enters at the front of its own priority band") {
                val journal = checkNotNull(newJournal())
                val q = "priority-retry-${UUID.randomUUID()}"
                val a = journal.enqueue(q, """{"r":"a"}""", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val b = journal.enqueue(q, """{"r":"b"}""", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val c = journal.enqueue(q, """{"r":"c"}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val first = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                first.shouldNotBeNull()
                first.itemId shouldBe a.itemId
                journal.retryItem(first.itemId, retryDelay = Duration.ZERO)

                // order within band 5 is unchanged (b enqueued before a's failure), and
                // band 5 still drains ahead of the priority-0 item: b, a, c
                val second = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                second.shouldNotBeNull()
                second.itemId shouldBe b.itemId
                second.priority shouldBe 5
                journal.completeItem(second.itemId)

                val third = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                third.shouldNotBeNull()
                third.itemId shouldBe a.itemId
                third.attempts shouldBe 1
                third.priority shouldBe 5
                journal.completeItem(third.itemId)

                val fourth = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                fourth.shouldNotBeNull()
                fourth.itemId shouldBe c.itemId
                journal.completeItem(fourth.itemId)
            }

            test("priority survives requeueItem: the requeued item leads even with a freshly bumped updated_at") {
                val journal = checkNotNull(newJournal())
                val q = "priority-requeue-${UUID.randomUUID()}"
                val a = journal.enqueue(q, """{"q":"a"}""", priority = 5).shouldBeInstanceOf<EnqueueResult.Accepted>()
                val b = journal.enqueue(q, """{"q":"b"}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                claimed.shouldNotBeNull()
                claimed.itemId shouldBe a.itemId
                journal.failItem(claimed.itemId)

                // items enqueued while a was terminal are priority 0; the requeued
                // priority-5 item leads the claim order despite the newest updated_at
                journal.enqueue(q, """{"q":"c"}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                advanceTime(Duration.ofMillis(5))
                journal.requeueItem(a.itemId) shouldBe RequeueResult.REQUEUED

                val requeued = journal.listQueueItems(q, QueueItemStatus.PENDING).single { it.itemId == a.itemId }
                requeued.priority shouldBe 5

                val next = journal.claimNextItem(q, maxConcurrency = 3, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                next.shouldNotBeNull()
                next.itemId shouldBe a.itemId
                next.priority shouldBe 5
            }

            test("enqueue past maxDepth is refused with honest counts and frees up as items drain") {
                val journal = checkNotNull(newJournal())
                val q = "depth-${UUID.randomUUID()}"
                val first = journal.enqueue(q, """{"d":1}""", maxDepth = 2L).shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.enqueue(q, """{"d":2}""", maxDepth = 2L).shouldBeInstanceOf<EnqueueResult.Accepted>()

                val refused = journal.enqueue(q, """{"d":3}""", maxDepth = 2L).shouldBeInstanceOf<EnqueueResult.Refused>()
                refused.queueName shouldBe q
                refused.maxDepth shouldBe 2L
                refused.currentDepth shouldBe 2L
                journal.queueDepth(q) shouldBe 2L

                // terminal items leave the depth: freeing one slot admits the next enqueue
                journal.completeItem(first.itemId)
                journal.enqueue(q, """{"d":4}""", maxDepth = 2L).shouldBeInstanceOf<EnqueueResult.Accepted>()

                // DEAD items are inspectable history, not pending depth: they do not count
                val running = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                running.shouldNotBeNull()
                journal.deadLetterItem(running.itemId)
                // the DEAD row left the depth while the other PENDING item still counts
                journal.queueDepth(q) shouldBe 1L

                // drain the last PENDING item: an empty queue admits work at any cap —
                // neither the DEAD row nor the COMPLETED rows count toward the depth
                val drained = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                drained.shouldNotBeNull()
                journal.completeItem(drained.itemId)
                journal.queueDepth(q) shouldBe 0L
                journal.enqueue(q, """{"d":5}""", maxDepth = 1L).shouldBeInstanceOf<EnqueueResult.Accepted>()
            }

            test("a full queue still deduplicates and a duplicate enqueue is not refused by the depth gate") {
                val journal = checkNotNull(newJournal())
                val q = "depth-dedup-${UUID.randomUUID()}"
                val existing = journal.enqueue(q, """{"k":1}""", deduplicationKey = "key-1", maxDepth = 1L)
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()

                // the queue is at its cap, but the keyed work already sits in it
                val dup = journal.enqueue(q, """{"k":2}""", deduplicationKey = "key-1", maxDepth = 1L)
                    .shouldBeInstanceOf<EnqueueResult.Duplicate>()
                dup.itemId shouldBe existing.itemId
                dup.workflowId shouldBe existing.workflowId
            }

            test("maxDepth null keeps the enqueue unbounded (byte-identical default)") {
                val journal = checkNotNull(newJournal())
                val q = "depth-null-${UUID.randomUUID()}"
                repeat(3) { n ->
                    journal.enqueue(q, """{"n":$n}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                }
                journal.queueDepth(q) shouldBe 3L
            }

            test("maxLaunchesPerSecond refuses claims while the trailing window is full and resumes after it clears") {
                val journal = checkNotNull(newJournal())
                val q = "rate-${UUID.randomUUID()}"
                repeat(3) { n ->
                    journal.enqueue(q, """{"n":$n}""")
                }

                val claim: suspend (String) -> QueueItemRecord? = { worker ->
                    journal.claimNextItem(
                        q,
                        maxConcurrency = 3,
                        workerId = worker,
                        leaseDuration = Duration.ofSeconds(30),
                        maxLaunchesPerSecond = 2,
                    )
                }
                claim("w1").shouldNotBeNull()
                claim("w2").shouldNotBeNull()
                // two launches in the trailing second: the third claim is refused
                claim("w3").shouldBeNull()

                advanceTime(Duration.ofMillis(1_100))

                // the window has cleared on the backend clock: claiming resumes
                claim("w4").shouldNotBeNull()
            }

            test("claimedAt is written on fresh claims, retry re-claims, and expired-lease adoptions") {
                val journal = checkNotNull(newJournal())
                val q = "claimed-at-${UUID.randomUUID()}"
                val item = journal.enqueue(q, """{"c":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                // fresh claim writes it
                val first = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofMillis(50))
                first.shouldNotBeNull()
                first.claimedAt.shouldNotBeNull()

                // retry re-claim writes it again (issue-#106 path)
                journal.retryItem(first.itemId, retryDelay = Duration.ZERO)
                val retried = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofMillis(50))
                retried.shouldNotBeNull()
                retried.itemId shouldBe item.itemId
                retried.attempts shouldBe 1
                retried.claimedAt.shouldNotBeNull()

                // expired-lease adoption writes it (D5 path)
                advanceTime(Duration.ofMillis(80))
                val adopted = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w3", leaseDuration = Duration.ofSeconds(30))
                adopted.shouldNotBeNull()
                adopted.itemId shouldBe item.itemId
                adopted.leasedBy shouldBe "w3"
                adopted.claimedAt.shouldNotBeNull()

                // a never-claimed item has no claimedAt
                val fresh = journal.enqueue(q, """{"c":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val record = journal.getQueueItem(fresh.itemId).shouldNotBeNull()
                record.claimedAt.shouldBeNull()
            }

            test("a stale completeItem does not resurrect a DEAD item (issue #243 finding 1)") {
                val journal = checkNotNull(newJournal())
                val q = "stale-complete-${UUID.randomUUID()}"
                val item = journal.enqueue(q, """{"s":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                // an admin dead-letters the RUNNING item under the (stale) consumer
                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                claimed.shouldNotBeNull()
                journal.deadLetterItem(claimed.itemId)

                // the stale consumer verdict must not overwrite the terminal verdict
                journal.completeItem(item.itemId)
                journal.getQueueItem(item.itemId).shouldNotBeNull().status shouldBe QueueItemStatus.DEAD
            }

            test("a stale failItem does not un-complete a COMPLETED item (issue #243 finding 1)") {
                val journal = checkNotNull(newJournal())
                val q = "stale-fail-${UUID.randomUUID()}"
                val item = journal.enqueue(q, """{"s":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.completeItem(item.itemId)

                // the stale verdict must not move the terminal item to FAILED
                journal.failItem(item.itemId)
                journal.getQueueItem(item.itemId).shouldNotBeNull().status shouldBe QueueItemStatus.COMPLETED
            }

            test("enqueueAndAwait raises QueueItemRefusedException on a refused enqueue; a duplicate still awaits") {
                val journal = checkNotNull(newJournal())
                val q = "await-refused-${UUID.randomUUID()}"
                // the shared contract backends are full Journals (Suspendo needs both halves)
                val fullJournal = journal as Journal
                val existing = journal.enqueue(q, """{"a":1}""", deduplicationKey = "await-key", maxDepth = 1L)
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()

                val refused = shouldThrow<QueueItemRefusedException> {
                    Suspendo.enqueueAndAwait<String, Unit>(fullJournal, q, """{"a":2}""", maxDepth = 1L)
                }
                refused.queueName shouldBe q
                refused.maxDepth shouldBe 1L
                refused.currentDepth shouldBe 1L

                // the duplicate of the EXISTING item is not refused by the gate: it
                // awaits the live item and resolves when it completes
                journal.completeItem(existing.itemId)
                val resolved = Suspendo.enqueueAndAwait<String, Unit>(
                    fullJournal,
                    q,
                    """{"a":3}""",
                    deduplicationKey = "await-key",
                    maxDepth = 1L,
                )
                resolved shouldBe Unit
            }
        }
    }
}
