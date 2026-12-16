package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import java.time.Duration
import java.time.Instant

/**
 * Engine tests for D16 follow-up schedule operations: bounded historical backfill
 * ([Suspendo.backfillSchedule] / [SchedulePoller.backfill]) and on-demand trigger
 * ([Suspendo.triggerSchedule] / [SchedulePoller.triggerNow]).
 */
class ScheduleOpsSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")

    test("Suspendo.backfillSchedule and SchedulePoller.backfill enforce bounds, dedup, and capability checks") {
        shouldThrow<IllegalArgumentException> { BackfillBounds(maxWindow = Duration.ZERO) }
        shouldThrow<IllegalArgumentException> { BackfillBounds(maxWindow = Duration.ofSeconds(-1)) }
        shouldThrow<IllegalArgumentException> { BackfillBounds(maxTicks = 0) }

        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null
            override suspend fun markRunning(ref: StepRef) = Unit
            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }
        val id = ScheduleId("hourly-backfill")
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.backfillSchedule(bareJournal, id, start, start.plusSeconds(3600))
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.triggerSchedule(bareJournal, id)
        }

        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)
        val ran = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { at ->
                    step("run") { "${at.epochSecond}" }
                    ran.add(at)
                },
            ),
        )

        // Fire 01:00 normally, then backfill [01:00, 03:00] via poller -> skips 01:00, runs 02:00 & 03:00
        clock.advanceBy(Duration.ofHours(1))
        poller.pollOnce().size shouldBe 1
        val h1 = Instant.parse("2026-01-01T01:00:00Z")
        val h2 = Instant.parse("2026-01-01T02:00:00Z")
        val h3 = Instant.parse("2026-01-01T03:00:00Z")
        val h4 = Instant.parse("2026-01-01T04:00:00Z")
        poller.backfill(id, h1, h3).map { it.scheduledAt } shouldContainExactly listOf(h2, h3)
        ran shouldContainExactly listOf(h1, h2, h3)
        journal
            .lookup(StepRef(scheduleWorkflowId(id, h2), "run"))
            .shouldBeInstanceOf<StepOutcome.Completed>()
            .payload shouldBe "${h2.epochSecond}"

        // Direct Suspendo.backfillSchedule claims 04:00 only and rejects oversized window
        Suspendo.backfillSchedule(journal, id, h2, h4).map { it.scheduledAt } shouldContainExactly listOf(h4)
        shouldThrow<IllegalArgumentException> {
            Suspendo.backfillSchedule(journal, id, h1, h4, BackfillBounds(maxTicks = 2))
        }
    }

    test("SchedulePoller.triggerNow and Suspendo.triggerSchedule fire on-demand and respect overlap SKIP") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("on-demand")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val fired = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { at ->
                    fired.add(at)
                    if (fired.size == 1) {
                        started.complete(Unit)
                        release.await()
                    }
                    step("exec") { "ok" }
                },
            ),
        )

        // Trigger 01:00 early at 00:10 -> starts immediately and advances nextDueAt to 02:00
        clock.advanceBy(Duration.ofMinutes(10))
        val inFlight = async { poller.triggerNow(id) }
        started.await()
        journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")

        // Second trigger while 01:00 is still RUNNING -> OverlapSkipped, nextDueAt stays 02:00
        val conflict = Suspendo.triggerSchedule(journal, id, clock)
            .shouldBeInstanceOf<TriggerScheduleResult.OverlapSkipped>()
        conflict.activeWorkflowId shouldBe scheduleWorkflowId(id, Instant.parse("2026-01-01T01:00:00Z"))
        journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")

        // Release 01:00 -> finishes; reaching 01:00 wall time must not double-fire
        release.complete(Unit)
        inFlight.await().shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
        clock.advanceBy(Duration.ofMinutes(50))
        poller.pollOnce() shouldBe emptyList()

        // Trigger 02:00 early at 01:00 -> succeeds now that prior run finished
        val second = poller.triggerNow(id).shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
        second.claimed.scheduledAt shouldBe Instant.parse("2026-01-01T02:00:00Z")
        fired shouldContainExactly listOf(
            Instant.parse("2026-01-01T01:00:00Z"),
            Instant.parse("2026-01-01T02:00:00Z"),
        )
    }

    test("SchedulePoller.triggerNow respects overlap SKIP while a scheduled run is yielded on delayUntil") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("sleeping-on-demand")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)

        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(id to { delayUntil("nap", Duration.ofHours(2)) }),
        )

        val first = poller.triggerNow(id).shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
        val blocked = poller.triggerNow(id).shouldBeInstanceOf<TriggerScheduleResult.OverlapSkipped>()
        blocked.activeWorkflowId shouldBe first.claimed.workflowId
        journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")
    }
})
