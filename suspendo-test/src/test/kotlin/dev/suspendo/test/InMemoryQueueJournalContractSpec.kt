package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant

/** Verifies [InMemoryJournal] against [AbstractQueueJournalContract] plus crash-mid-item recovery (D18). */
class InMemoryQueueJournalContractSpec : AbstractQueueJournalContract(
    newJournal = { InMemoryJournal(clock) },
    advanceTime = { clock.advanceBy(it) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-03T10:00:00Z"))
    }

    init {
        test("crash-mid-item recovery re-claims item after lease expiry and skips completed steps") {
            val localClock = VirtualClock(Instant.parse("2026-12-03T12:00:00Z"))
            val journal = InMemoryJournal(localClock)
            val enqueued = Suspendo.enqueue(journal, "invoices", "inv-99").shouldBeInstanceOf<EnqueueResult.Accepted>()

            var step1Runs = 0
            var step2Runs = 0
            var failOnSecondStep = true

            val spec = QueueSpec<String>("invoices", maxConcurrency = 1) { invoiceId ->
                step("charge") {
                    step1Runs++
                    "charged:$invoiceId"
                }
                if (failOnSecondStep) {
                    // Simulate worker crash mid-item (cancellation leaves item RUNNING with active lease)
                    throw kotlinx.coroutines.CancellationException("simulated worker crash")
                }
                step("receipt") {
                    step2Runs++
                    "sent:$invoiceId"
                }
            }

            val poller1 = QueuePoller(
                journal = journal,
                queues = listOf(spec),
                workerId = "worker-1",
                leaseDuration = Duration.ofSeconds(10),
                clock = localClock,
            )

            runCatching { poller1.pollOnce() }
            step1Runs shouldBe 1
            step2Runs shouldBe 0
            journal.listQueueItems("invoices", QueueItemStatus.RUNNING).map { it.itemId } shouldBe listOf(enqueued.itemId)

            // Before lease expiry, another worker cannot claim
            val poller2 = QueuePoller(
                journal = journal,
                queues = listOf(spec),
                workerId = "worker-2",
                leaseDuration = Duration.ofSeconds(10),
                clock = localClock,
            )
            failOnSecondStep = false
            poller2.pollOnce() shouldBe emptyList()

            // After lease expiry, worker-2 adopts the item and skips already-completed step1
            localClock.advanceBy(Duration.ofSeconds(11))
            val recovered = poller2.pollOnce()
            recovered.map { it.itemId } shouldBe listOf(enqueued.itemId)
            step1Runs shouldBe 1
            step2Runs shouldBe 1
            journal.listQueueItems("invoices", QueueItemStatus.COMPLETED).map { it.itemId } shouldBe listOf(enqueued.itemId)
        }
    }
}
