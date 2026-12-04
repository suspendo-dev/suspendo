package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.queueWorkflowId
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
                val r1 = journal.enqueue(q, """{"k":1}""")
                val r2 = journal.enqueue(q, """{"k":2}""")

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
                val r1 = journal.enqueue(q, """{"x":1}""")
                val r2 = journal.enqueue(q, """{"x":2}""")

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
                val r1 = journal.enqueue(q, """{"a":1}""")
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
                val r1 = journal.enqueue(q, """{"r":1}""")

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
                val r1 = journal.enqueue(q, """{"f":1}""")
                val r2 = journal.enqueue(q, """{"f":2}""")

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
                val r1 = journal.enqueue(q, """{"d":1}""")
                val r2 = journal.enqueue(q, """{"d":2}""")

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
                val r1 = journal.enqueue(q, """{"d":1}""")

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
        }
    }
}
