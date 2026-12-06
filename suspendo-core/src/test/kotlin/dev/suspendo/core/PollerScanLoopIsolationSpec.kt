package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

/**
 * Scan-loop isolation (issue #174): a non-cancellation failure escaping one
 * [QueuePoller.pollOnce] scan is delivered to the scope's [CoroutineExceptionHandler]
 * and the loop keeps scanning on [QueuePoller.scanInterval] — the same rule for
 * [SchedulePoller], [SignalPoller], and [TimerPoller]. In a scope without a handler
 * the job fails exactly as before, and [CancellationException] from a scan still
 * cancels the loop. All waiting is bounded `withTimeout` — no real-time assertions.
 */
class PollerScanLoopIsolationSpec : FunSpec({

    test("a failed queue scan is delivered to the scope's handler and later scans keep processing") {
        val inner = FakeQueueJournal()
        val journal = FlakyClaimQueueJournal(inner, failOn = 1) { IllegalStateException("scan blip") }
        val failure = CompletableDeferred<Throwable>()
        val processed = CompletableDeferred<String>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<String>("jobs", maxConcurrency = 1) { payload -> processed.complete(payload) },
            ),
            scanInterval = Duration.ofMillis(20),
        )
        val scope = CoroutineScope(
            Dispatchers.Default + CoroutineExceptionHandler { _, cause -> failure.complete(cause) },
        )
        val job = poller.start(scope)
        try {
            // the first scan fails: the handler receives that exception, the job survives it
            withTimeout(5_000) { failure.await().message } shouldBe "scan blip"
            job.isActive shouldBe true

            // a later scan still claims and completes a newly enqueued item
            Suspendo.enqueue(journal, "jobs", "later")
            withTimeout(5_000) { processed.await() } shouldBe "later"
            // the completion is journaled after the handler returns: wait for it, never race it
            withTimeout(5_000) {
                while (inner.listQueueItems("jobs", QueueItemStatus.COMPLETED).isEmpty()) delay(10)
            }
            job.isActive shouldBe true
        } finally {
            scope.cancel()
        }
    }

    test("a failed schedule scan is delivered to the scope's handler and later scans keep running") {
        val inner = InMemoryJournal()
        val scans = AtomicInteger()
        val journal = object : Journal by inner, ScheduleJournal by inner {
            override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? {
                if (scans.incrementAndGet() == 1) error("scan blip")
                return inner.claimDueSchedule(now)
            }
        }
        val failure = CompletableDeferred<Throwable>()
        val poller = SchedulePoller(
            journal = journal,
            scanInterval = Duration.ofMillis(20),
            handlers = emptyMap(),
        )
        val scope = CoroutineScope(
            Dispatchers.Default + CoroutineExceptionHandler { _, cause -> failure.complete(cause) },
        )
        val job = poller.start(scope)
        try {
            withTimeout(5_000) { failure.await().message } shouldBe "scan blip"
            job.isActive shouldBe true

            // a later scan runs and reaches the journal again
            withTimeout(5_000) { while (scans.get() < 2) delay(10) }
            job.isActive shouldBe true
        } finally {
            scope.cancel()
        }
    }

    test("a failed signal scan is delivered to the scope's handler and later scans keep running") {
        val inner = InMemoryJournal()
        val scans = AtomicInteger()
        val journal = object : Journal by inner, SignalJournal by inner {
            override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> {
                if (scans.incrementAndGet() == 1) error("scan blip")
                return inner.pollDueSignalWaits(now)
            }
        }
        val failure = CompletableDeferred<Throwable>()
        val poller = SignalPoller(journal, scanInterval = Duration.ofMillis(20)) { }
        val scope = CoroutineScope(
            Dispatchers.Default + CoroutineExceptionHandler { _, cause -> failure.complete(cause) },
        )
        val job = poller.start(scope)
        try {
            withTimeout(5_000) { failure.await().message } shouldBe "scan blip"
            job.isActive shouldBe true

            // a later scan runs and reaches the journal again
            withTimeout(5_000) { while (scans.get() < 2) delay(10) }
            job.isActive shouldBe true
        } finally {
            scope.cancel()
        }
    }

    test("a failed timer scan is delivered to the scope's handler and later scans keep delivering") {
        val inner = InMemoryJournal()
        val due = TimerRecord(TimerRef(WorkflowId("wf-timer"), "remind"), Instant.now().minusSeconds(60), TimerStatus.SCHEDULED)
        inner.scheduleTimer(due)
        val scans = AtomicInteger()
        val journal = object : Journal by inner {
            override suspend fun pollDueTimers(now: Instant): List<TimerRecord> {
                if (scans.incrementAndGet() == 1) error("scan blip")
                return inner.pollDueTimers(now)
            }
        }
        val failure = CompletableDeferred<Throwable>()
        val delivered = CompletableDeferred<TimerRecord>()
        val poller = TimerPoller(journal, Clock.system, Duration.ofMillis(20)) { delivered.complete(it) }
        val scope = CoroutineScope(
            Dispatchers.Default + CoroutineExceptionHandler { _, cause -> failure.complete(cause) },
        )
        val job = poller.start(scope)
        try {
            withTimeout(5_000) { failure.await().message } shouldBe "scan blip"
            job.isActive shouldBe true

            // a later scan delivers the due timer the failed scan missed
            withTimeout(5_000) { delivered.await() } shouldBe due
            job.isActive shouldBe true
        } finally {
            scope.cancel()
        }
    }

    test("without a CoroutineExceptionHandler the failing scan still fails the job") {
        val journal = FlakyClaimQueueJournal(FakeQueueJournal(), failOn = 1) { IllegalStateException("scan blip") }
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(QueueSpec<String>("jobs", maxConcurrency = 1) { }),
            scanInterval = Duration.ofMillis(20),
        )
        val job = poller.start(CoroutineScope(Dispatchers.Default))
        withTimeout(5_000) { job.join() }
        job.isActive shouldBe false
        journal.scans.get() shouldBe 1 // the loop stopped: no later scan ran
    }

    test("CancellationException from a scan still cancels the loop and is not delivered to the handler") {
        val journal = FlakyClaimQueueJournal(FakeQueueJournal(), failOn = 1) { CancellationException("cancelled mid-scan") }
        val handlerSaw = CompletableDeferred<Throwable>()
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(QueueSpec<String>("jobs", maxConcurrency = 1) { }),
            scanInterval = Duration.ofMillis(20),
        )
        val scope = CoroutineScope(
            Dispatchers.Default + CoroutineExceptionHandler { _, cause -> handlerSaw.complete(cause) },
        )
        val job = poller.start(scope)
        withTimeout(5_000) { job.join() }
        job.isCancelled shouldBe true
        journal.scans.get() shouldBe 1 // the loop stopped: no later scan ran
        handlerSaw.isCompleted shouldBe false // cancellation is not routed to the handler
        scope.cancel()
    }
})

/**
 * Flaky claim wrapper: the [failOn]-th (1-based) `claimNextItem` call throws
 * [failure], every other call delegates to [inner] — lets a spec fail exactly
 * one queue scan and count the scans the loop performed.
 */
private class FlakyClaimQueueJournal(
    private val inner: FakeQueueJournal,
    private val failOn: Int,
    private val failure: () -> Throwable,
) : QueueJournal by inner, Journal by inner {
    val scans = AtomicInteger()

    @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        if (scans.incrementAndGet() == failOn) throw failure()
        return inner.claimNextItem(queueName, maxConcurrency, workerId, leaseDuration, maxLaunchesPerSecond)
    }
}
