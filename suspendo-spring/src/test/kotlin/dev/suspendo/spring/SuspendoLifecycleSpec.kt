package dev.suspendo.spring

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import org.springframework.context.SmartLifecycle
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class SuspendoLifecycleSpec : FunSpec({

    test("start launches the configured workers; stop drains and releases them") {
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 3, drainTimeoutMillis = 1000),
        )

        lifecycle.start()

        lifecycle.isRunning() shouldBe true
        lifecycle.workerJobs().size shouldBe 3
        lifecycle.workerJobs().all { it.isActive } shouldBe true

        lifecycle.stop()

        lifecycle.isRunning() shouldBe false
        // no leaked coroutines: drain joined every worker before stop returned
        lifecycle.workerJobs().all { it.isCompleted } shouldBe true
    }

    test("start is idempotent — no duplicate workers") {
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 2, drainTimeoutMillis = 1000),
        )
        lifecycle.start()
        lifecycle.start()

        lifecycle.workerJobs().size shouldBe 2
        lifecycle.stop()
    }

    test("stop waits for in-flight work, accepts no new work, then runs the callback") {
        val inFlightStarted = CompletableDeferred<Unit>()
        val inFlightFinish = CompletableDeferred<Unit>()
        var polls = 0
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 5000),
            poll = {
                polls++
                if (polls == 1) {
                    inFlightStarted.complete(Unit)
                    inFlightFinish.await() // simulated long in-flight step
                    true
                } else {
                    false
                }
            },
        )
        lifecycle.start()
        inFlightStarted.await()

        val callbackRan = AtomicBoolean(false)
        coroutineScope {
            val stop = async { lifecycle.stop { callbackRan.set(true) } }
            withTimeout(5.seconds) { while (!lifecycle.isDraining()) delay(5) }
            // draining began while the step is still in flight
            lifecycle.workerJobs().single().isActive shouldBe true
            inFlightFinish.complete(Unit)
            stop.await()
        }

        polls shouldBe 1 // no new work pulled after draining began
        callbackRan.get() shouldBe true
        lifecycle.workerJobs().single().isCompleted shouldBe true
    }

    test("stop is bounded by the drain timeout; held in-flight work is released by close") {
        val pollEntered = CompletableDeferred<Unit>()
        val neverFinish = CompletableDeferred<Unit>()
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 50),
            poll = {
                pollEntered.complete(Unit)
                neverFinish.await()
                true
            },
        )
        lifecycle.start()
        pollEntered.await()

        withTimeout(5.seconds) { lifecycle.stop { } }

        lifecycle.isRunning() shouldBe false
        // close after the timed-out drain cancels the held worker
        withTimeout(5.seconds) { lifecycle.workerJobs().forEach { it.join() } }
        lifecycle.workerJobs().single().isActive shouldBe false
    }

    test("stop without start still runs the callback and touches no workers") {
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
        )

        val callbackRan = AtomicBoolean(false)
        lifecycle.stop { callbackRan.set(true) }

        callbackRan.get() shouldBe true
        lifecycle.workerJobs() shouldBe emptyList()
        lifecycle.isRunning() shouldBe false
    }

    test("double stop is safe — the drain runs once, callbacks always run") {
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
        )
        lifecycle.start()
        val secondCallbackRan = AtomicBoolean(false)

        lifecycle.stop()
        lifecycle.stop { secondCallbackRan.set(true) }

        secondCallbackRan.get() shouldBe true
        lifecycle.workerJobs().all { it.isCompleted } shouldBe true
    }

    test("phase places the drain ahead of typical web-server shutdown phases") {
        val lifecycle = SuspendoLifecycle(
            journal = FakeJournal(),
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
        )

        // Spring Boot web-server lifecycles: graceful shutdown at
        // DEFAULT_PHASE - 1024, server stop at DEFAULT_PHASE - 2048
        // (WebServerApplicationContext). Higher phase stops earlier, so the
        // drain must complete before either.
        lifecycle.phase shouldBe SmartLifecycle.DEFAULT_PHASE
        lifecycle.phase shouldBeGreaterThan (SmartLifecycle.DEFAULT_PHASE - 1024)
        lifecycle.isAutoStartup shouldBe true
    }

    test("a failing poll kills only its own worker") {
        val errors = CopyOnWriteArrayList<Throwable>()
        val failingPollEntered = CompletableDeferred<Unit>()
        val firstPoll = AtomicBoolean(true)
        val host = PollingWorkerHost(
            workerCount = 2,
            poll = {
                if (firstPoll.compareAndSet(true, false)) {
                    failingPollEntered.complete(Unit)
                    error("poll failed")
                }
                false
            },
            onWorkerError = { errors += it },
        )
        host.start()
        failingPollEntered.await()
        withTimeout(5.seconds) { while (errors.isEmpty()) delay(5) }

        errors.single().message shouldBe "poll failed"
        // the sibling keeps polling; the dead worker does not hang the drain
        host.workerJobs().count { it.isActive } shouldBe 1
        host.drain(5.seconds) shouldBe DrainResult.Drained
        host.close()
    }

    test("settings reject non-positive values") {
        shouldThrow<IllegalArgumentException> {
            SuspendoSettings(workers = 0, drainTimeoutMillis = 1000)
        }.message shouldBe "Suspendo `workers` must be positive, got 0"

        shouldThrow<IllegalArgumentException> {
            SuspendoSettings(workers = 1, drainTimeoutMillis = 0)
        }.message shouldBe "Suspendo `drain-timeout-millis` must be positive, got 0"
    }

    test("hosted schedule, signal, and queue pollers start with lifecycle and cancel on stop") {
        val journal = object : FakeJournal(), ScheduleJournal, SignalJournal, QueueJournal {
            override suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord = error("unused")
            override suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord? = null
            override suspend fun listSchedules(): List<ScheduleRecord> = emptyList()
            override suspend fun pauseSchedule(id: ScheduleId): Boolean = false
            override suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean = false
            override suspend fun deleteSchedule(id: ScheduleId): Boolean = false
            override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? = null
            override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) = Unit
            @Suppress("LongParameterList") // overrides ScheduleJournal.backfillSchedule
            override suspend fun backfillSchedule(
                id: ScheduleId,
                from: Instant,
                to: Instant,
                bounds: BackfillBounds,
            ): List<ClaimedSchedule> = emptyList()
            override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
                TriggerScheduleResult.NotFound
            override suspend fun sendSignal(
                workflowId: WorkflowId,
                signalName: String,
                payload: String?,
                idempotencyKey: String?,
            ): SendSignalResult = error("unused")
            override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? = null
            override suspend fun resolveOrRegisterWait(
                ref: SignalWaitRef,
                signalName: String,
                deadline: Instant?,
                now: Instant,
            ): SignalWaitRecord = error("unused")
            override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> = emptyList()
            override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> = emptyList()
            override suspend fun enqueue(
                queueName: String,
                payload: String?,
                deduplicationKey: String?,
                priority: Int,
                maxDepth: Long?,
            ): EnqueueResult = error("unused")
            @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
            override suspend fun claimNextItem(
                queueName: String,
                maxConcurrency: Int,
                workerId: String,
                leaseDuration: Duration,
                maxLaunchesPerSecond: Int?,
            ): QueueItemRecord? = null
            override suspend fun completeItem(itemId: QueueItemId) = Unit
            override suspend fun failItem(itemId: QueueItemId) = Unit
            override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) = Unit
            override suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration) = Unit
            override suspend fun markWorkflowCompleted(workflowId: WorkflowId) = Unit
            override suspend fun markWorkflowFailed(workflowId: WorkflowId) = Unit
            override suspend fun deadLetterItem(itemId: QueueItemId) = Unit
            override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = RequeueResult.NOT_FOUND
            override suspend fun pauseQueue(queueName: String): Boolean = false
            override suspend fun resumeQueue(queueName: String): Boolean = false
            override suspend fun isQueuePaused(queueName: String): Boolean = false
            override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long = 0L
            override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = null
            override suspend fun listQueueItems(
                queueName: String,
                status: QueueItemStatus?,
                limit: Int?,
            ): List<QueueItemRecord> = emptyList()
            override suspend fun queueDepth(queueName: String): Long = 0L
        }
        val lifecycle = SuspendoLifecycle(
            journal = journal,
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
            pollers = SuspendoPollers(
                schedulePoller = SchedulePoller(journal, scanInterval = Duration.ofHours(1), handlers = emptyMap()),
                signalPoller = SignalPoller(journal, scanInterval = Duration.ofHours(1)) { },
                queuePoller = QueuePoller(journal, queues = emptyList(), scanInterval = Duration.ofHours(1)),
            ),
        )

        lifecycle.start()
        lifecycle.schedulePollerJob?.isActive shouldBe true
        lifecycle.signalPollerJob?.isActive shouldBe true
        lifecycle.queuePollerJob?.isActive shouldBe true

        lifecycle.stop()
        lifecycle.schedulePollerJob?.isCancelled shouldBe true
        lifecycle.signalPollerJob?.isCancelled shouldBe true
        lifecycle.queuePollerJob?.isCancelled shouldBe true
    }

    test("a failing queue item does not stop the hosted queue poller") {
        val journal = object : FakeJournal(), QueueJournal {
            private val items = LinkedHashMap<QueueItemId, QueueItemRecord>()
            private var nextId = 1L
            override suspend fun enqueue(
                queueName: String,
                payload: String?,
                deduplicationKey: String?,
                priority: Int,
                maxDepth: Long?,
            ): EnqueueResult {
                val id = QueueItemId(nextId++)
                val workflowId = WorkflowId("queue:$queueName:$id")
                items[id] = QueueItemRecord(
                    id,
                    queueName,
                    deduplicationKey,
                    workflowId,
                    payload,
                    QueueItemStatus.PENDING,
                    priority = priority,
                )
                return EnqueueResult.Accepted(id, workflowId)
            }
            @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
            override suspend fun claimNextItem(
                queueName: String,
                maxConcurrency: Int,
                workerId: String,
                leaseDuration: Duration,
                maxLaunchesPerSecond: Int?,
            ): QueueItemRecord? {
                val now = Instant.now()
                val running = items.values.count { it.queueName == queueName && it.status == QueueItemStatus.RUNNING }
                val next = if (running >= maxConcurrency) {
                    null
                } else {
                    items.values.firstOrNull { it.queueName == queueName && it.status == QueueItemStatus.PENDING }
                } ?: return null
                val claimed = next.copy(
                    status = QueueItemStatus.RUNNING,
                    leasedBy = workerId,
                    leaseUntil = now.plus(leaseDuration),
                    claimedAt = now,
                )
                items[claimed.itemId] = claimed
                return claimed
            }
            override suspend fun completeItem(itemId: QueueItemId) {
                items[itemId]?.let { items[it.itemId] = it.copy(status = QueueItemStatus.COMPLETED, leasedBy = null, leaseUntil = null) }
            }
            override suspend fun failItem(itemId: QueueItemId) {
                items[itemId]?.let { items[it.itemId] = it.copy(status = QueueItemStatus.FAILED, leasedBy = null, leaseUntil = null) }
            }
            override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) = error("unused")
            override suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration) = error("unused")
            override suspend fun markWorkflowCompleted(workflowId: WorkflowId) = error("unused")
            override suspend fun markWorkflowFailed(workflowId: WorkflowId) = error("unused")
            override suspend fun deadLetterItem(itemId: QueueItemId) = error("unused")
            override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = error("unused")
            override suspend fun pauseQueue(queueName: String): Boolean = error("unused")
            override suspend fun resumeQueue(queueName: String): Boolean = error("unused")
            override suspend fun isQueuePaused(queueName: String): Boolean = error("unused")
            override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long = error("unused")
            override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = items[itemId]
            override suspend fun listQueueItems(
                queueName: String,
                status: QueueItemStatus?,
                limit: Int?,
            ): List<QueueItemRecord> {
                require(limit == null || limit > 0) { "limit must be positive when given, got $limit" }
                return items.values
                    .filter { it.queueName == queueName && (status == null || it.status == status) }
                    .let { records -> if (limit == null) records else records.take(limit) }
            }
            override suspend fun queueDepth(queueName: String): Long = error("unused")
        }
        val processed = CopyOnWriteArrayList<String>()
        val lifecycle = SuspendoLifecycle(
            journal = journal,
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
            pollers = SuspendoPollers(
                queuePoller = QueuePoller(
                    journal = journal,
                    queues = listOf(
                        QueueSpec<String>("jobs", maxConcurrency = 1) { payload ->
                            if (payload == "bad") error("boom") else processed.add(payload)
                        },
                    ),
                    scanInterval = Duration.ofMillis(10),
                ),
            ),
        )
        lifecycle.start()
        try {
            Suspendo.enqueue(journal, "jobs", "bad")
            withTimeout(5.seconds) {
                while (journal.listQueueItems("jobs", QueueItemStatus.FAILED).isEmpty()) delay(5)
            }
            // the failed item's rethrown exception must not end the hosted scan loop
            lifecycle.queuePollerJob?.isActive shouldBe true

            // a good item enqueued afterwards is still processed by a later scan
            Suspendo.enqueue(journal, "jobs", "good")
            withTimeout(5.seconds) {
                while (journal.listQueueItems("jobs", QueueItemStatus.COMPLETED).isEmpty()) delay(5)
            }
            processed shouldBe listOf("good")
            lifecycle.queuePollerJob?.isActive shouldBe true
        } finally {
            lifecycle.stop()
        }
    }
})
