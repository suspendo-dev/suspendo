package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant

/** Verifies [InMemoryJournal] against [AbstractQueueControlsContract] (D22) on the injected clock. */
class InMemoryQueueControlsContractSpec : AbstractQueueControlsContract(
    newJournal = { InMemoryJournal(clock) },
    advanceTime = { clock.advanceBy(it) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-05T10:00:00Z"))
    }

    init {
        test("rate gate releases with the injected clock and the adopted claim rewrites claimedAt") {
            val journal = InMemoryJournal(clock)
            val first = journal.enqueue("controls-extra", "a")
                .shouldBeInstanceOf<EnqueueResult.Accepted>()
            val firstClaim = journal.claimNextItem(
                "controls-extra",
                maxConcurrency = 1,
                workerId = "w1",
                leaseDuration = Duration.ofMillis(500),
            ).shouldNotBeNull()
            firstClaim.claimedAt.shouldNotBeNull()

            // the launch sits in the trailing window: a cap of 1 refuses until the clock moves
            // (the item's lease is expired by then, so the gate is the only blocker)
            clock.advanceBy(Duration.ofMillis(600))
            journal.claimNextItem(
                "controls-extra",
                maxConcurrency = 1,
                workerId = "w2",
                leaseDuration = Duration.ofSeconds(30),
                maxLaunchesPerSecond = 1,
            ).shouldBeNull()

            // window cleared: the expired-lease adoption goes through the gate and
            // writes a fresh claimed_at (D22: every launch counts, adoptions included)
            clock.advanceBy(Duration.ofSeconds(2))
            val adopted = journal.claimNextItem(
                "controls-extra",
                maxConcurrency = 1,
                workerId = "w2",
                leaseDuration = Duration.ofSeconds(30),
                maxLaunchesPerSecond = 1,
            ).shouldNotBeNull()
            adopted.claimedAt.shouldNotBeNull()
            adopted.leasedBy shouldBe "w2"

            // the persisted record carries the latest launch instant
            val record = journal.getQueueItem(first.itemId).shouldNotBeNull()
            record.claimedAt shouldBe adopted.claimedAt
            record.status shouldBe QueueItemStatus.RUNNING
        }
    }
}
