package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import kotlin.time.toKotlinDuration

/**
 * End-to-end engine tests for scheduled workflows (design notes, D16):
 * startup reconciliation (`Suspendo.applySchedules`), [SchedulePoller] firing,
 * overlap SKIP/ALLOW, missed-run SKIP_MISSED and bounded FIRE_ONCE_LATEST,
 * pause/resume/delete without touching started runs, and capability fail-fast.
 */
class ScheduleEngineSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")

    test("applySchedules reconciles across restarts: unchanged preserves state, changed recomputes, unlisted kept") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val billingId = ScheduleId("billing")
        val legacyId = ScheduleId("legacy-other-replica")

        val initialSpecs = listOf(
            ScheduleSpec(billingId, ScheduleTrigger.Cron("0 * * * *")),
            ScheduleSpec(legacyId, ScheduleTrigger.Cron("0 0 * * *")),
        )
        Suspendo.applySchedules(journal, initialSpecs, clock)
        journal.pauseSchedule(billingId) shouldBe true

        // Restart 1: same billing spec (legacy omitted during rolling deploy) -> PAUSED & nextDueAt preserved, legacy kept
        clock.advanceBy(Duration.ofMinutes(30))
        Suspendo.applySchedules(journal, listOf(initialSpecs.first()), clock)
        journal.lookupSchedule(billingId)?.status shouldBe ScheduleStatus.PAUSED
        journal.lookupSchedule(billingId)?.nextDueAt shouldBe Instant.parse("2026-01-01T01:00:00Z")
        journal.lookupSchedule(legacyId).shouldNotBeNull()

        // Restart 2: billing cron expression changed -> nextDueAt recomputed from current clock
        val updatedSpec = ScheduleSpec(
            id = billingId,
            trigger = ScheduleTrigger.Cron("45 * * * *"),
            zone = ZoneId.of("UTC"),
        )
        Suspendo.applySchedules(journal, listOf(updatedSpec), clock)
        journal.lookupSchedule(billingId)?.nextDueAt shouldBe Instant.parse("2026-01-01T00:45:00Z")
        journal.lookupSchedule(billingId)?.status shouldBe ScheduleStatus.PAUSED
    }

    test("applySchedules rejects duplicate ids and non-ScheduleJournal backends fail fast") {
        val journal = InMemoryJournal()
        val id = ScheduleId("dup")
        val spec = ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))
        shouldThrow<IllegalArgumentException> {
            Suspendo.applySchedules(journal, listOf(spec, spec))
        }

        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null
            override suspend fun markRunning(ref: StepRef) = Unit
            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.applySchedules(bareJournal, listOf(spec))
        }
        shouldThrowExactly<UnsupportedOperationException> {
            SchedulePoller(bareJournal, handlers = emptyMap())
        }
        shouldThrow<IllegalArgumentException> {
            SchedulePoller(journal, scanInterval = Duration.ZERO, handlers = emptyMap())
        }
    }

    test("SchedulePoller fires deterministic workflow id, executes durable steps, and completes OneShot") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("daily-report")
        val fireAt = start.plusSeconds(3600)
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.OneShot(fireAt))), clock)

        val fired = mutableListOf<Pair<WorkflowId, Instant>>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { scheduledAt ->
                    val tag = step("build") { "ok-${scheduledAt.epochSecond}" }
                    fired.add(workflowId to scheduledAt)
                    tag shouldBe "ok-${fireAt.epochSecond}"
                },
            ),
        )

        poller.pollOnce() shouldBe emptyList()
        clock.advanceBy(Duration.ofHours(1))
        val claimed = poller.pollOnce()

        val expectedWfId = WorkflowId("schedule:daily-report:${fireAt.epochSecond}")
        claimed.map { it.workflowId } shouldContainExactly listOf(expectedWfId)
        fired shouldContainExactly listOf(expectedWfId to fireAt)
        journal.lookupSchedule(id)?.status shouldBe ScheduleStatus.COMPLETED
        journal.lookupSchedule(id)?.nextDueAt.shouldBeNull()
        poller.pollOnce() shouldBe emptyList()
    }

    test("overlap SKIP suppresses next tick while a scheduled run is in-flight or yielded on delayUntil") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("hourly-sync")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

        val startedGate = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val invocations = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { scheduledAt ->
                    invocations.add(scheduledAt)
                    if (invocations.size == 1) {
                        startedGate.complete(Unit)
                        releaseFirst.await()
                    }
                    step("work") { "done" }
                },
            ),
        )

        // Start 01:00 tick and hold it in-flight
        clock.advanceBy(Duration.ofHours(1))
        val firstJob = async { poller.pollOnce() }
        startedGate.await()

        // 02:00 arrives while 01:00 is still running -> SKIP blocks it and advances nextDueAt to 03:00
        clock.advanceBy(Duration.ofHours(1))
        poller.pollOnce() shouldBe emptyList()
        journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T03:00:00Z")

        // Release 01:00 -> finishes -> 03:00 fires normally
        releaseFirst.complete(Unit)
        firstJob.await()
        clock.advanceBy(Duration.ofHours(1))
        val third = poller.pollOnce()
        third.map { it.scheduledAt } shouldContainExactly listOf(Instant.parse("2026-01-01T03:00:00Z"))
        invocations shouldContainExactly listOf(
            Instant.parse("2026-01-01T01:00:00Z"),
            Instant.parse("2026-01-01T03:00:00Z"),
        )
    }

    test("overlap SKIP stays active when a scheduled run yields via delayUntil") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("sleeping-job")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to {
                    delayUntil("nap", Duration.ofHours(2))
                },
            ),
        )

        clock.advanceBy(Duration.ofHours(1)) // 01:00 fires and yields until 03:00
        val first = poller.pollOnce()
        first.size shouldBe 1

        clock.advanceBy(Duration.ofHours(1)) // 02:00 arrives while 01:00 is still sleeping -> skipped
        poller.pollOnce() shouldBe emptyList()
        journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T03:00:00Z")
    }

    test("missed-run SKIP_MISSED skips outage ticks while FIRE_ONCE_LATEST fires once inside catchupWindow only") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val skipId = ScheduleId("skip-outage")
        val insideId = ScheduleId("catchup-inside")
        val outsideId = ScheduleId("catchup-outside")

        Suspendo.applySchedules(
            journal,
            listOf(
                ScheduleSpec(skipId, ScheduleTrigger.Cron("0 * * * *"), missedRun = MissedRunPolicy.SKIP_MISSED),
                ScheduleSpec(
                    insideId,
                    ScheduleTrigger.Cron("0 * * * *"),
                    missedRun = MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(30)),
                ),
                ScheduleSpec(
                    outsideId,
                    ScheduleTrigger.Cron("0 * * * *"),
                    missedRun = MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(10)),
                ),
            ),
            clock,
        )

        val fired = mutableListOf<Pair<ScheduleId, Instant>>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                skipId to { at -> fired.add(skipId to at) },
                insideId to { at -> fired.add(insideId to at) },
                outsideId to { at -> fired.add(outsideId to at) },
            ),
        )

        // Outage from 00:00 to 04:20 (missed 01:00, 02:00, 03:00, 04:00; latest is 20m old)
        clock.advanceBy(Duration.ofHours(4).plusMinutes(20))
        poller.pollOnce()

        fired shouldContainExactly listOf(insideId to Instant.parse("2026-01-01T04:00:00Z"))
        journal.lookupSchedule(skipId)?.nextDueAt shouldBe Instant.parse("2026-01-01T05:00:00Z")
        journal.lookupSchedule(insideId)?.nextDueAt shouldBe Instant.parse("2026-01-01T05:00:00Z")
        journal.lookupSchedule(outsideId)?.nextDueAt shouldBe Instant.parse("2026-01-01T05:00:00Z")
    }

    test("pause and delete stop future ticks without cancelling or altering an already-started run") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("pausable")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

        val started = CompletableDeferred<Unit>()
        val finishGate = CompletableDeferred<Unit>()
        var completedCount = 0
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to {
                    started.complete(Unit)
                    finishGate.await()
                    step("final") { "done" }
                    completedCount++
                },
            ),
        )

        clock.advanceBy(Duration.ofHours(1))
        val inFlight = launch { poller.pollOnce() }
        started.await()

        // Pause and delete while tick 1 is running: tick 1 still completes normally
        journal.pauseSchedule(id) shouldBe true
        journal.deleteSchedule(id) shouldBe true
        finishGate.complete(Unit)
        inFlight.join()

        completedCount shouldBe 1
        clock.advanceBy(Duration.ofHours(2))
        poller.pollOnce() shouldBe emptyList()
    }

    test("SchedulePoller scan loop runs on virtual time until cancelled and unblocks next tick after failure") {
        runTest {
            val clock = VirtualClock(startAt = start)
            val journal = InMemoryJournal()
            val id = ScheduleId("looped")
            Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

            val fired = mutableListOf<Instant>()
            val poller = SchedulePoller(
                journal = journal,
                clock = clock,
                scanInterval = Duration.ofMinutes(30),
                handlers = mapOf(id to { at -> fired.add(at) }),
            )

            val job = poller.start(backgroundScope)
            runCurrent()
            fired shouldBe emptyList()

            clock.advanceBy(Duration.ofHours(1))
            advanceTimeBy(Duration.ofMinutes(30).toKotlinDuration())
            runCurrent()

            fired shouldContainExactly listOf(Instant.parse("2026-01-01T01:00:00Z"))
            job.cancelAndJoin()
        }

        // Business failure marks run FAILED so next tick is not permanently blocked under SKIP
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val failId = ScheduleId("flaky")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(failId, ScheduleTrigger.Cron("0 * * * *"))), clock)
        var attempts = 0
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                failId to {
                    attempts++
                    if (attempts == 1) error("transient downstream failure")
                },
            ),
        )

        clock.advanceBy(Duration.ofHours(1))
        shouldThrow<IllegalStateException> { poller.pollOnce() }
        clock.advanceBy(Duration.ofHours(1))
        poller.pollOnce().size shouldBe 1
        attempts shouldBe 2
    }
})
