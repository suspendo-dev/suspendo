package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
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
 * Shared Kotest contract every [QueueJournal] backend must satisfy (design notes, D18).
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is unavailable, e.g.
 * Docker absent) and an optional [advanceTime] hook for lease-expiry tests.
 *
 * The payload contract is any `String?` (D13 amendment, issue #191): two literal
 * round-trip cases pin that a plain-text payload, or one containing U+0000, is
 * enqueued, claimed, and listed verbatim.
 */
public abstract class AbstractQueueJournalContract(
    private val newJournal: () -> QueueJournal?,
    private val advanceTime: suspend (Duration) -> Unit = { kotlinx.coroutines.delay(it.toMillis()) },
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("enqueue persists PENDING items with deterministic workflowId and FIFO claim order") {
                val journal = checkNotNull(newJournal())
                val q = "emails-${UUID.randomUUID()}"
                val first = journal.enqueue(q, """{"id":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val second = journal.enqueue(q, """{"id":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                first.workflowId shouldBe queueWorkflowId(q, first.itemId)
                second.workflowId shouldBe queueWorkflowId(q, second.itemId)
                journal.queueDepth(q) shouldBe 2L

                val c1 = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                c1.itemId shouldBe first.itemId
                c1.status shouldBe QueueItemStatus.RUNNING
                c1.leasedBy shouldBe "w1"

                val c2 = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                c2.shouldNotBeNull()
                c2.itemId shouldBe second.itemId
                journal.queueDepth(q) shouldBe 0L
            }

            test("deduplicationKey returns Duplicate with existing itemId and workflowId") {
                val journal = checkNotNull(newJournal())
                val q1 = "orders-${UUID.randomUUID()}"
                val q2 = "other-${UUID.randomUUID()}"
                val first = journal.enqueue(q1, """{"n":1}""", deduplicationKey = "order-42")
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()
                val dup = journal.enqueue(q1, """{"n":2}""", deduplicationKey = "order-42")
                    .shouldBeInstanceOf<EnqueueResult.Duplicate>()

                dup.itemId shouldBe first.itemId
                dup.workflowId shouldBe first.workflowId
                journal.queueDepth(q1) shouldBe 1L

                journal.enqueue(q2, """{"n":2}""", deduplicationKey = "order-42")
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()
            }

            test("maxConcurrency gates claimNextItem while enqueue still persists PENDING items") {
                val journal = checkNotNull(newJournal())
                val q = "jobs-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"k":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"k":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                c1.itemId shouldBe r1.itemId

                journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
                journal.enqueue(q, """{"k":3}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.queueDepth(q) shouldBe 2L

                journal.completeItem(c1.itemId)
                val c2 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                c2.shouldNotBeNull()
                c2.itemId shouldBe r2.itemId
            }

            test("failItem marks item FAILED and releases its concurrency slot") {
                val journal = checkNotNull(newJournal())
                val q = "work-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"x":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"x":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                journal.failItem(c1.itemId)

                journal.listQueueItems(q, QueueItemStatus.FAILED).map { it.itemId } shouldBe listOf(r1.itemId)
                val c2 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                c2.shouldNotBeNull()
                c2.itemId shouldBe r2.itemId
            }

            test("expired lease RUNNING item is re-adopted before claiming newer PENDING items") {
                val journal = checkNotNull(newJournal())
                val q = "recover-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"a":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.enqueue(q, """{"a":2}""")

                val lease = Duration.ofMillis(50)
                val c1 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "crashed-w1", leaseDuration = lease)
                c1.shouldNotBeNull()
                c1.itemId shouldBe r1.itemId

                advanceTime(Duration.ofMillis(80))

                val adopted = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                adopted.shouldNotBeNull()
                adopted.itemId shouldBe r1.itemId
                adopted.leasedBy shouldBe "w2"
                journal.listQueueItems(q) shouldHaveSize 2
            }

            test("retryItem returns the item to PENDING with attempts+1 behind the retryDelay claim gate") {
                val journal = checkNotNull(newJournal())
                val q = "retry-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"r":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                c1.attempts shouldBe 0

                journal.retryItem(c1.itemId, retryDelay = Duration.ofMillis(80))

                val retried = journal.listQueueItems(q, QueueItemStatus.PENDING).single()
                retried.itemId shouldBe r1.itemId
                retried.attempts shouldBe 1
                retried.workflowId shouldBe r1.workflowId

                // gated: not claimable before retryDelay elapses on the backend's clock
                journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()

                advanceTime(Duration.ofMillis(120))

                val reclaimed = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                reclaimed.shouldNotBeNull()
                reclaimed.itemId shouldBe r1.itemId
                reclaimed.attempts shouldBe 1
            }

            test("a retried item does not jump ahead of items enqueued before its failure") {
                val journal = checkNotNull(newJournal())
                val q = "fifo-retry-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"f":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"f":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                c1.itemId shouldBe r1.itemId
                journal.retryItem(c1.itemId, retryDelay = Duration.ZERO)

                // retryDelay elapsed (ZERO) but the item re-enters PENDING behind r2
                val next = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                next.shouldNotBeNull()
                next.itemId shouldBe r2.itemId
            }

            test("deadLetterItem transitions a RUNNING item to DEAD, releasing the slot and the depth") {
                val journal = checkNotNull(newJournal())
                val q = "dead-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"d":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"d":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                journal.deadLetterItem(c1.itemId)

                journal.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
                // the DEAD item left the pending depth; r2 is the only item still waiting
                journal.queueDepth(q) shouldBe 1L

                // slot released by the DEAD transition, and DEAD items are never claimed again
                val c2 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                c2.shouldNotBeNull()
                c2.itemId shouldBe r2.itemId
                journal.claimNextItem(q, maxConcurrency = 1, workerId = "w3", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
            }

            test("deadLetterItem on a PENDING item moves it to DEAD without claiming") {
                val journal = checkNotNull(newJournal())
                val q = "dead-pending-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"d":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                journal.deadLetterItem(r1.itemId)

                journal.listQueueItems(q, QueueItemStatus.DEAD).map { it.itemId } shouldBe listOf(r1.itemId)
                journal.queueDepth(q) shouldBe 0L
                journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
            }

            test("getQueueItem returns the persisted record by id and null for unknown ids") {
                val journal = checkNotNull(newJournal())
                val q = "read-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"g":1}""", deduplicationKey = "dedup-g")
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()

                val record = journal.getQueueItem(r1.itemId)
                record.shouldNotBeNull()
                record.itemId shouldBe r1.itemId
                record.queueName shouldBe q
                record.deduplicationKey shouldBe "dedup-g"
                record.workflowId shouldBe queueWorkflowId(q, r1.itemId)
                // payload present as persisted; exact fidelity is backend-specific (Postgres
                // JSONB normalizes whitespace), so the contract pins only presence
                record.payload.shouldNotBeNull()
                record.status shouldBe QueueItemStatus.PENDING
                record.attempts shouldBe 0

                // lifecycle statuses are returned as persisted
                journal.completeItem(r1.itemId)
                journal.getQueueItem(r1.itemId).shouldNotBeNull()
                    .status shouldBe QueueItemStatus.COMPLETED

                journal.getQueueItem(QueueItemId(999_999_999L)).shouldBeNull()
            }

            test("requeueItem returns a FAILED item to PENDING at the FIFO tail with a fresh failure budget") {
                val journal = checkNotNull(newJournal())
                val q = "requeue-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"q":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"q":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val c1 = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                c1.shouldNotBeNull()
                c1.itemId shouldBe r1.itemId
                journal.failItem(c1.itemId)

                // clock-ordered backends must see the requeue strictly after r2's updated_at
                advanceTime(Duration.ofMillis(5))
                val r3 = journal.enqueue(q, """{"q":3}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                advanceTime(Duration.ofMillis(5))

                journal.requeueItem(r1.itemId) shouldBe RequeueResult.REQUEUED

                // the row is PENDING again with attempts reset to 0 and no lease held
                val requeued = journal.listQueueItems(q, QueueItemStatus.PENDING).single { it.itemId == r1.itemId }
                requeued.attempts shouldBe 0
                requeued.leasedBy.shouldBeNull()
                requeued.leaseUntil.shouldBeNull()
                requeued.workflowId shouldBe r1.workflowId
                journal.countQueueItems(q, QueueItemStatus.PENDING) shouldBe 3L

                // r1 re-enters at the TAIL: items enqueued while it was dead drain first
                val first = journal.claimNextItem(q, maxConcurrency = 3, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                first.shouldNotBeNull()
                first.itemId shouldBe r2.itemId
                val second = journal.claimNextItem(q, maxConcurrency = 3, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                second.shouldNotBeNull()
                second.itemId shouldBe r3.itemId
                val third = journal.claimNextItem(q, maxConcurrency = 3, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                third.shouldNotBeNull()
                third.itemId shouldBe r1.itemId
                journal.claimNextItem(q, maxConcurrency = 3, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
            }

            test("requeueItem works from DEAD and keeps payload and deduplicationKey unchanged") {
                val journal = checkNotNull(newJournal())
                val q = "requeue-dead-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"d":1}""", deduplicationKey = "dedup-d")
                    .shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.deadLetterItem(r1.itemId)

                journal.requeueItem(r1.itemId) shouldBe RequeueResult.REQUEUED

                val requeued = journal.getQueueItem(r1.itemId).shouldNotBeNull()
                requeued.status shouldBe QueueItemStatus.PENDING
                requeued.deduplicationKey shouldBe "dedup-d"
                requeued.payload.shouldNotBeNull()
                requeued.workflowId shouldBe queueWorkflowId(q, r1.itemId)

                // a duplicate enqueue still resolves to the live-again item
                val dup = journal.enqueue(q, """{"d":2}""", deduplicationKey = "dedup-d")
                    .shouldBeInstanceOf<EnqueueResult.Duplicate>()
                dup.itemId shouldBe r1.itemId
                dup.workflowId shouldBe r1.workflowId

                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                claimed.shouldNotBeNull()
                claimed.itemId shouldBe r1.itemId
                claimed.attempts shouldBe 0
            }

            test("requeueItem refuses non-terminal items with NOT_TERMINAL and leaves the row unchanged") {
                val journal = checkNotNull(newJournal())
                val q = "requeue-live-${UUID.randomUUID()}"
                val pending = journal.enqueue(q, """{"p":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.requeueItem(pending.itemId) shouldBe RequeueResult.NOT_TERMINAL

                val running = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                running.shouldNotBeNull()
                journal.requeueItem(running.itemId) shouldBe RequeueResult.NOT_TERMINAL
                journal.listQueueItems(q, QueueItemStatus.RUNNING).map { it.itemId } shouldBe listOf(pending.itemId)

                journal.completeItem(pending.itemId)
                journal.requeueItem(pending.itemId) shouldBe RequeueResult.NOT_TERMINAL
                journal.listQueueItems(q, QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(pending.itemId)
            }

            test("requeueItem returns NOT_FOUND for unknown ids") {
                val journal = checkNotNull(newJournal())
                journal.requeueItem(QueueItemId(999_999_999L)) shouldBe RequeueResult.NOT_FOUND
            }

            test("a queue item payload that is not JSON round-trips literally") {
                // D13 amendment (issue #191): the payload contract is any String?,
                // so a plain-text payload must enqueue, claim, and list verbatim
                val journal = checkNotNull(newJournal())
                val q = "raw-${UUID.randomUUID()}"
                journal.enqueue(q, QUEUE_NON_JSON_PAYLOAD).shouldBeInstanceOf<EnqueueResult.Accepted>()

                journal.listQueueItems(q).single().payload shouldBe QUEUE_NON_JSON_PAYLOAD
                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    .shouldNotBeNull()
                claimed.payload shouldBe QUEUE_NON_JSON_PAYLOAD
            }

            test("a queue item payload containing U+0000 round-trips literally") {
                // U+0000 is unrepresentable in Postgres text/json — exact bytes back
                val journal = checkNotNull(newJournal())
                val q = "nul-${UUID.randomUUID()}"
                journal.enqueue(q, QUEUE_NUL_PAYLOAD).shouldBeInstanceOf<EnqueueResult.Accepted>()

                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    .shouldNotBeNull()
                claimed.payload shouldBe QUEUE_NUL_PAYLOAD
                journal.getQueueItem(claimed.itemId).shouldNotBeNull().payload shouldBe QUEUE_NUL_PAYLOAD
            }

            test("countQueueItems counts items per queue and status without listing rows") {
                val journal = checkNotNull(newJournal())
                val q1 = "count-a-${UUID.randomUUID()}"
                val q2 = "count-b-${UUID.randomUUID()}"

                val r1 = journal.enqueue(q1, """{"c":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q1, """{"c":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.enqueue(q2, """{"c":3}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                journal.countQueueItems(q1, QueueItemStatus.PENDING) shouldBe 2L
                journal.countQueueItems(q2, QueueItemStatus.PENDING) shouldBe 1L
                journal.countQueueItems(q1, QueueItemStatus.COMPLETED) shouldBe 0L

                journal.completeItem(r1.itemId)
                journal.failItem(r2.itemId)
                journal.countQueueItems(q1, QueueItemStatus.COMPLETED) shouldBe 1L
                journal.countQueueItems(q1, QueueItemStatus.FAILED) shouldBe 1L
                journal.countQueueItems(q1, QueueItemStatus.PENDING) shouldBe 0L
            }

            test("listQueueItems(limit) returns at most limit rows in the documented order; null and over-limit return all") {
                val journal = checkNotNull(newJournal())
                val q = "limit-${UUID.randomUUID()}"
                val ids = (1..5).map { n ->
                    journal.enqueue(q, """{"l":$n}""").shouldBeInstanceOf<EnqueueResult.Accepted>().itemId
                }

                // bounded: exactly the first `limit` rows of the documented itemId-ascending order
                val limited = journal.listQueueItems(q, limit = 3)
                limited shouldHaveSize 3
                limited.map { it.itemId } shouldBe ids.take(3)

                // null limit: everything, unchanged
                journal.listQueueItems(q).map { it.itemId } shouldBe ids

                // a limit larger than the row count returns all rows
                journal.listQueueItems(q, limit = 50).map { it.itemId } shouldBe ids

                // the limit combines with the status filter, bounded in the same order
                journal.completeItem(ids[0])
                journal.completeItem(ids[1])
                val pendingLimited = journal.listQueueItems(q, QueueItemStatus.PENDING, limit = 2)
                pendingLimited.map { it.itemId } shouldBe listOf(ids[2], ids[3])
            }

            test("listQueueItems rejects a non-positive limit with IllegalArgumentException naming the parameter") {
                val journal = checkNotNull(newJournal())
                val q = "limit-invalid-${UUID.randomUUID()}"
                journal.enqueue(q, """{"l":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val zero = shouldThrow<IllegalArgumentException> { journal.listQueueItems(q, limit = 0) }
                zero.message shouldBe "limit must be positive when given, got 0"

                val negative = shouldThrow<IllegalArgumentException> {
                    journal.listQueueItems(q, QueueItemStatus.PENDING, limit = -2)
                }
                negative.message shouldBe "limit must be positive when given, got -2"
            }
        }
    }
}

private const val QUEUE_NON_JSON_PAYLOAD = "ship it"
private const val QUEUE_NUL_PAYLOAD = "before\u0000after"
