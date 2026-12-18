package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.util.UUID

/**
 * Shared Kotest contract for the operator pause/resume claim gate (issue #291):
 * `pauseQueue` / `resumeQueue` / `isQueuePaused` and the dispatch-only gate inside
 * [QueueJournal.claimNextItem]. Every [QueueJournal] backend must satisfy it —
 * subclasses supply [newJournal] (returning `null` when the backend is unavailable,
 * e.g. Docker absent), an optional [advanceTime] hook for clock-window tests, and an
 * optional [renewJournal] hook that opens a **fresh journal over the same persisted
 * store** (a file-backed SQLite reopen, a new journal instance over the same
 * database) — the pause-survives-restart case registers only when it is supplied.
 *
 * Sibling of [AbstractQueueControlsContract] (its own class, not a growth of
 * [AbstractQueueJournalContract], which detekt's LargeClass bound already sizes).
 */
public abstract class AbstractQueuePauseContract(
    private val newJournal: () -> QueueJournal?,
    private val advanceTime: suspend (Duration) -> Unit = { kotlinx.coroutines.delay(it.toMillis()) },
    private val renewJournal: (() -> QueueJournal?)? = null,
) : FunSpec() {

    init {
        if (newJournal() != null) {
            test("pause gates claiming while a RUNNING item finishes; resume re-claims in FIFO order (issue #291)") {
                val journal = checkNotNull(newJournal())
                val q = "pause-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"p":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val r2 = journal.enqueue(q, """{"p":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                // r1 is in flight when the operator pauses
                val inFlight = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                inFlight.shouldNotBeNull()
                inFlight.itemId shouldBe r1.itemId

                journal.pauseQueue(q).shouldBe(true)
                journal.isQueuePaused(q).shouldBe(true)

                // paused: nothing new claims — r2 waits — while the in-flight item drains normally
                journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()
                journal.completeItem(inFlight.itemId)
                journal.getQueueItem(r1.itemId).shouldNotBeNull().status shouldBe QueueItemStatus.COMPLETED
                journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()

                // resume re-claims, preserving the FIFO order
                journal.resumeQueue(q).shouldBe(true)
                journal.isQueuePaused(q).shouldBe(false)
                val resumed = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                resumed.shouldNotBeNull()
                resumed.itemId shouldBe r2.itemId
            }

            test("parked items wait unclaimed while paused and re-claim after resume (issue #291)") {
                val journal = checkNotNull(newJournal())
                val q = "pause-parked-${UUID.randomUUID()}"
                val r1 = journal.enqueue(q, """{"y":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                claimed.shouldNotBeNull()
                journal.parkItem(claimed.itemId, retryDelay = Duration.ZERO)

                journal.pauseQueue(q).shouldBe(true)

                // the parked item's yield cadence elapses, but the pause outlasts it
                advanceTime(Duration.ofMillis(80))
                journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                    .shouldBeNull()

                journal.resumeQueue(q).shouldBe(true)
                val reclaimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w2", leaseDuration = Duration.ofSeconds(30))
                reclaimed.shouldNotBeNull()
                reclaimed.itemId shouldBe r1.itemId
                reclaimed.attempts shouldBe 0
            }

            test("pause and resume on an unknown queue return false; a known queue reports idempotent true (issue #291)") {
                val journal = checkNotNull(newJournal())
                val ghost = "ghost-${UUID.randomUUID()}"
                journal.pauseQueue(ghost).shouldBe(false)
                journal.resumeQueue(ghost).shouldBe(false)
                journal.isQueuePaused(ghost).shouldBe(false)

                val q = "known-${UUID.randomUUID()}"
                journal.enqueue(q, """{"k":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.isQueuePaused(q).shouldBe(false)
                journal.pauseQueue(q).shouldBe(true)
                // pausing an already-paused queue is an idempotent true, not a second state
                journal.pauseQueue(q).shouldBe(true)
                journal.resumeQueue(q).shouldBe(true)
                // resuming a not-paused queue is an idempotent true too
                journal.resumeQueue(q).shouldBe(true)
            }

            test("enqueue during pause still accepts, bounded by maxDepth as before (issue #291)") {
                val journal = checkNotNull(newJournal())
                val q = "pause-enqueue-${UUID.randomUUID()}"
                journal.enqueue(q, """{"e":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.pauseQueue(q).shouldBe(true)

                // dispatch-only: enqueue persists while paused
                journal.enqueue(q, """{"e":2}""").shouldBeInstanceOf<EnqueueResult.Accepted>()
                journal.queueDepth(q) shouldBe 2L
                // the depth refusal keeps its own path, pause or not
                journal.enqueue(q, """{"e":3}""", maxDepth = 2L)
                    .shouldBeInstanceOf<EnqueueResult.Refused>()

                journal.resumeQueue(q).shouldBe(true)
                val first = journal.claimNextItem(q, maxConcurrency = 2, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                first.shouldNotBeNull()
            }

            if (renewJournal != null) {
                test("paused state survives a journal restart over the same store (issue #291)") {
                    val journal = checkNotNull(newJournal())
                    val q = "restart-${UUID.randomUUID()}"
                    val r1 = journal.enqueue(q, """{"s":1}""").shouldBeInstanceOf<EnqueueResult.Accepted>()

                    journal.pauseQueue(q).shouldBe(true)

                    // a fresh journal over the same persisted store: the flag read, and
                    // the claim gate itself, carry over
                    val reopened = checkNotNull(renewJournal?.invoke())
                    reopened.isQueuePaused(q).shouldBe(true)
                    reopened.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                        .shouldBeNull()
                    reopened.resumeQueue(q).shouldBe(true)
                    val reclaimed = reopened.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                    reclaimed.shouldNotBeNull()
                    reclaimed.itemId shouldBe r1.itemId
                }
            }
        }
    }
}
