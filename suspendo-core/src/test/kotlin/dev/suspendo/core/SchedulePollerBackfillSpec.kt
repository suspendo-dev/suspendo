package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant

/**
 * Failure-policy tests for [SchedulePoller.backfill] (issue #178): every claimed
 * tick executes even when earlier ones fail — the first failure is rethrown with
 * the later ones attached as suppressed — while a [CancellationException] still
 * aborts the remaining ticks immediately.
 */
class SchedulePollerBackfillSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")

    test("backfill executes every claimed tick when the first handler fails and rethrows it with later failures suppressed") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("backfill-partial-failure")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)
        val h1 = Instant.parse("2026-01-01T01:00:00Z")
        val h2 = Instant.parse("2026-01-01T02:00:00Z")
        val h3 = Instant.parse("2026-01-01T03:00:00Z")

        val ran = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { at ->
                    ran.add(at)
                    if (at != h3) error("tick $at failed")
                },
            ),
        )
        clock.advanceBy(Duration.ofHours(3))

        val thrown = shouldThrowExactly<IllegalStateException> { poller.backfill(id, h1, h3) }
        thrown.message shouldBe "tick $h1 failed"
        thrown.suppressed.map { it.message } shouldContainExactly listOf("tick $h2 failed")
        ran shouldContainExactly listOf(h1, h2, h3)
    }

    test("backfill executes every claimed tick when all handlers fail and rethrows the first with the other two suppressed") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("backfill-all-failure")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)
        val h1 = Instant.parse("2026-01-01T01:00:00Z")
        val h2 = Instant.parse("2026-01-01T02:00:00Z")
        val h3 = Instant.parse("2026-01-01T03:00:00Z")

        val ran = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(id to { at -> ran.add(at); error("tick $at failed") }),
        )
        clock.advanceBy(Duration.ofHours(3))

        val thrown = shouldThrowExactly<IllegalStateException> { poller.backfill(id, h1, h3) }
        thrown.message shouldBe "tick $h1 failed"
        thrown.suppressed.map { it.message } shouldContainExactly listOf("tick $h2 failed", "tick $h3 failed")
        ran shouldContainExactly listOf(h1, h2, h3)
    }

    test("backfill aborts the remaining ticks immediately when a handler throws CancellationException") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val id = ScheduleId("backfill-cancellation")
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))), clock)
        val h1 = Instant.parse("2026-01-01T01:00:00Z")
        val h2 = Instant.parse("2026-01-01T02:00:00Z")
        val h3 = Instant.parse("2026-01-01T03:00:00Z")

        val cancellation = CancellationException("host is shutting down")
        val ran = mutableListOf<Instant>()
        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(
                id to { at ->
                    ran.add(at)
                    if (at == h1) throw cancellation
                },
            ),
        )
        clock.advanceBy(Duration.ofHours(3))

        val thrown = shouldThrowExactly<CancellationException> { poller.backfill(id, h1, h3) }
        thrown shouldBe cancellation
        ran shouldContainExactly listOf(h1)
    }
})
