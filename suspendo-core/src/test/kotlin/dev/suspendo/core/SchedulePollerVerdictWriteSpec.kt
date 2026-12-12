package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

/**
 * The tick-verdict boundary (issue #243 finding 2): a schedule tick whose handler
 * succeeded but whose success-verdict write failed must surface the verdict write's
 * own failure — it must never be reclassified as a failed tick (a `completed = false`
 * write) by the handler-failure branch.
 */
class SchedulePollerVerdictWriteSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")

    test("a failing success-verdict write propagates as itself, without a completed=false flip") {
        val clock = VirtualClock(startAt = start)
        val id = ScheduleId("verdict-blip")
        val fireAt = start.plusSeconds(3600)

        val verdictWrites = mutableListOf<Boolean>()
        val base = InMemoryJournal()
        val journal = object : Journal by base, ScheduleJournal by base {
            override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) {
                verdictWrites += completed
                if (completed) error("simulated verdict-write blip")
            }
        }
        Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.OneShot(fireAt))), clock)

        val poller = SchedulePoller(
            journal = journal,
            clock = clock,
            handlers = mapOf(id to { _ -> step("work") { "done" } }),
        )

        clock.advanceBy(Duration.ofHours(1))
        val failure = shouldThrow<IllegalStateException> { poller.pollOnce() }

        // the verdict write's own failure surfaces; the handler-failure branch never
        // flipped the successful tick with a completed=false write
        failure.message shouldBe "simulated verdict-write blip"
        verdictWrites shouldBe listOf(true)
    }
})
