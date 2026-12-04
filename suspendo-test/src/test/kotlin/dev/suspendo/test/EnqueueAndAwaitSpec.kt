package dev.suspendo.test

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.JsonStepCodec
import dev.suspendo.core.QueueItemFailedException
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant

/**
 * End-to-end [Suspendo.enqueueAndAwait] / [Suspendo.enqueueAndAwaitOrNull] against the
 * real [QueuePoller] over the testkit [InMemoryJournal] (design notes, D18; issue #108):
 * payload round-trip, crash-retry resolution, dead-letter typing, immediate `FAILED`
 * typing, dedup composition, and a virtual-clock timeout — zero real sleeps (the wait's
 * delay seam drives the scans and the shared [VirtualClock]).
 */
class EnqueueAndAwaitSpec : FunSpec({

    fun waitClock(clock: VirtualClock, poller: QueuePoller): suspend (Duration) -> Unit = { step ->
        clock.advanceBy(step)
        runCatching { poller.pollOnce() } // a failing scan aborts itself; the wait keeps polling
    }

    test("happy path: typed payload round-trips and the result step payload decodes") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        val processed = mutableListOf<String>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { payload ->
                    processed.add(payload)
                    step("result") { JsonStepCodec().encode("done:${payload}", serializer<String>()) }
                },
            ),
            clock = clock,
        )

        val result = Suspendo.enqueueAndAwait(
            journal, "jobs", "task-1", serializer<String>(),
            resultStepName = "result",
            resultSerializer = serializer<String>(),
            pollInterval = Duration.ofMillis(50),
            clock = clock,
            delay = waitClock(clock, poller),
        )

        result shouldBe "done:task-1"
        processed shouldBe listOf("task-1")
        journal.getQueueItem(journal.listQueueItems("jobs").single().itemId)
            .shouldNotBeNull().status shouldBe QueueItemStatus.COMPLETED
    }

    test("consumer crash then retry resolves once the second execution succeeds") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        var executions = 0
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>(
                    "jobs", maxConcurrency = 1, maxFailures = 2,
                    retryDelay = Duration.ofMillis(100),
                ) { payload ->
                    executions++
                    if (executions == 1) error("transient boom")
                    step("result") { JsonStepCodec().encode("recovered:${payload}", serializer<String>()) }
                },
            ),
            clock = clock,
        )
        val enq = Suspendo.enqueue(journal, "jobs", "flaky-1", deduplicationKey = "k1")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()

        val result = Suspendo.enqueueAndAwait(
            journal, "jobs", "flaky-1", serializer<String>(),
            deduplicationKey = "k1",
            resultStepName = "result",
            resultSerializer = serializer<String>(),
            pollInterval = Duration.ofMillis(50),
            clock = clock,
            delay = waitClock(clock, poller),
        )

        result shouldBe "recovered:flaky-1"
        executions shouldBe 2
        journal.getQueueItem(enq.itemId).shouldNotBeNull().attempts shouldBe 1
    }

    test("DEAD after the retry cap surfaces as QueueItemFailedException, even through OrNull") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>(
                    "jobs", maxConcurrency = 1, maxFailures = 1,
                    retryDelay = Duration.ZERO,
                ) { error("permanent boom") },
            ),
            clock = clock,
        )

        val thrown = shouldThrow<QueueItemFailedException> {
            Suspendo.enqueueAndAwaitOrNull(
                journal, "jobs", "doomed", timeout = Duration.ofSeconds(30),
                serializer<String>(),
                resultSerializer = serializer<Unit>(),
                pollInterval = Duration.ofMillis(50),
                clock = clock,
                delay = waitClock(clock, poller),
            )
        }

        thrown.status shouldBe QueueItemStatus.DEAD
        // exec 1 fails -> attempts=1 (== cap, retried); exec 2 fails past the cap -> DEAD.
        // deadLetterItem records status only, so the row keeps the retry counter (1).
        thrown.attempts shouldBe 1
        thrown.queueName shouldBe "jobs"
    }

    test("immediate FAILED (no failure policy) surfaces as QueueItemFailedException") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { error("boom without a policy") },
            ),
            clock = clock,
        )

        val thrown = shouldThrow<QueueItemFailedException> {
            Suspendo.enqueueAndAwait(
                journal, "jobs", "doomed", serializer<String>(),
                resultSerializer = serializer<Unit>(),
                pollInterval = Duration.ofMillis(50),
                clock = clock,
                delay = waitClock(clock, poller),
            )
        }

        thrown.status shouldBe QueueItemStatus.FAILED
        thrown.attempts shouldBe 0
    }

    test("a second producer with the same deduplicationKey awaits and receives the same outcome") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { payload ->
                    step("result") { JsonStepCodec().encode("done:${payload}", serializer<String>()) }
                },
            ),
            clock = clock,
        )

        val first = Suspendo.enqueueAndAwait(
            journal, "jobs", "shared", serializer<String>(),
            deduplicationKey = "k-shared",
            resultStepName = "result",
            resultSerializer = serializer<String>(),
            pollInterval = Duration.ofMillis(50),
            clock = clock,
            delay = waitClock(clock, poller),
        )
        var ticks = 0
        val duplicate = Suspendo.enqueueAndAwait(
            journal, "jobs", "shared", serializer<String>(),
            deduplicationKey = "k-shared",
            resultStepName = "result",
            resultSerializer = serializer<String>(),
            pollInterval = Duration.ofMillis(50),
            clock = clock,
            delay = { ticks++ },
        )

        first shouldBe "done:shared"
        duplicate shouldBe "done:shared"
        ticks shouldBe 0 // the duplicate resolves from the already-COMPLETED item
    }

    test("timeout returns null after the virtual clock passes the deadline; the item stays PENDING") {
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        val journal = InMemoryJournal(clock)
        val enq = Suspendo.enqueue(journal, "jobs", "never-dispatched", deduplicationKey = "k-timeout")
            .shouldBeInstanceOf<EnqueueResult.Accepted>()

        var ticks = 0
        val result = Suspendo.enqueueAndAwaitOrNull(
            journal, "jobs", "never-dispatched", timeout = Duration.ofSeconds(3),
            serializer<String>(),
            deduplicationKey = "k-timeout",
            resultSerializer = serializer<Unit>(),
            pollInterval = Duration.ofMillis(500),
            clock = clock,
            delay = { ticks++; clock.advanceBy(it) },
        )

        result.shouldBeNull()
        ticks shouldBe 6
        clock.now() shouldBe Instant.parse("2026-12-04T00:00:03Z")
        journal.getQueueItem(enq.itemId).shouldNotBeNull().status shouldBe QueueItemStatus.PENDING
    }
})
