package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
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
        }
    }
}
