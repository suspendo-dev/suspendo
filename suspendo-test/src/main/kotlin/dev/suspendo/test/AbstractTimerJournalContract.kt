package dev.suspendo.test

import dev.suspendo.core.TimerJournal
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID

/**
 * The canonical timer protocol contract (design notes D4) as a shared Kotest
 * base: every [TimerJournal] backend must satisfy these cases. Storage
 * backends subclass it with their journal factory — the testkit
 * `InMemoryJournal`, `PostgresJournal`, `SqliteJournal` — so durable-sleep
 * semantics stay pinned across implementations instead of drifting per
 * backend.
 *
 * The factory may return `null` when the backend is unavailable in the current
 * environment (e.g. no Docker daemon for the Postgres specs) — no cases are
 * registered then, matching [AbstractJournalContract],
 * [AbstractStepStatusCountsContract], and [AbstractRunListingContract].
 *
 * Cases run on the shared journal instance in declaration order with unique
 * workflow ids per case, and every case drains (marks `FIRED`) every timer it
 * schedules so later cases always assert against a clean poll.
 */
public abstract class AbstractTimerJournalContract(
    newJournal: () -> TimerJournal?,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        val timerDueAt = Instant.parse("2026-01-01T00:00:00Z")

        fun newTimerRef(tag: String, name: String = "remind"): TimerRef =
            TimerRef(WorkflowId("timer-$tag-${UUID.randomUUID()}"), name)

        test("a scheduled timer polls as due only once its deadline has passed") {
            val timer = newTimerRef("due")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.pollDueTimers(timerDueAt.minusSeconds(1)) shouldBe emptyList()
            journal.pollDueTimers(timerDueAt) shouldBe
                listOf(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
        }

        test("a fired timer is never polled again") {
            val timer = newTimerRef("fired")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
            journal.lookupTimer(timer) shouldBe TimerRecord(timer, timerDueAt, TimerStatus.FIRED)
            journal.pollDueTimers(timerDueAt) shouldBe emptyList()
        }

        test("marking an unknown timer is a no-op") {
            val timer = newTimerRef("unknown")
            journal.markTimerFired(timer)
            journal.lookupTimer(timer) shouldBe null
            journal.pollDueTimers(timerDueAt) shouldBe emptyList()
        }

        test("markTimerFired is idempotent — firing twice keeps the record consumed") {
            val timer = newTimerRef("idempotent")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
            journal.markTimerFired(timer)
            journal.pollDueTimers(timerDueAt) shouldBe emptyList()
            journal.lookupTimer(timer) shouldBe TimerRecord(timer, timerDueAt, TimerStatus.FIRED)
        }

        test("timers are unique per workflow, not globally") {
            val timer = newTimerRef("unique")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.lookupTimer(TimerRef(WorkflowId("${timer.workflowId.value}-other"), "remind")) shouldBe null
            journal.markTimerFired(timer)
        }

        test("rescheduling the same timer ref replaces the record") {
            val timer = newTimerRef("reschedule")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            val rescheduled = TimerRecord(timer, timerDueAt.plusSeconds(60), TimerStatus.SCHEDULED)
            journal.scheduleTimer(rescheduled)
            journal.lookupTimer(timer) shouldBe rescheduled
            journal.markTimerFired(timer)
        }

        test("due timers deliver in due-time, workflow, name order — and the scan never mutates") {
            val prefix = "timer-order-${UUID.randomUUID()}"
            val late = TimerRecord(TimerRef(WorkflowId("$prefix-b"), "remind"), timerDueAt.plusSeconds(60), TimerStatus.SCHEDULED)
            val sameTimeThird = TimerRecord(TimerRef(WorkflowId("$prefix-b"), "bbb"), timerDueAt, TimerStatus.SCHEDULED)
            val sameTimeSecond = TimerRecord(TimerRef(WorkflowId("$prefix-b"), "aaa"), timerDueAt, TimerStatus.SCHEDULED)
            val sameTimeFirst = TimerRecord(TimerRef(WorkflowId("$prefix-a"), "remind"), timerDueAt, TimerStatus.SCHEDULED)
            val notDue = TimerRecord(TimerRef(WorkflowId("$prefix-c"), "remind"), timerDueAt.plusSeconds(3600), TimerStatus.SCHEDULED)
            listOf(late, notDue, sameTimeThird, sameTimeSecond, sameTimeFirst).forEach { journal.scheduleTimer(it) }

            // at `timerDueAt` only the three same-deadline timers are due; `late` is not
            journal.pollDueTimers(timerDueAt) shouldBe listOf(sameTimeFirst, sameTimeSecond, sameTimeThird)
            // one minute later all four are due — in due-time, workflow, name order
            val expected = listOf(sameTimeFirst, sameTimeSecond, sameTimeThird, late)
            journal.pollDueTimers(timerDueAt.plusSeconds(60)) shouldBe expected
            // a repeated scan re-delivers — the scan never mutates
            journal.pollDueTimers(timerDueAt.plusSeconds(60)) shouldBe expected
            // drain: consume everything scheduled so later scans start clean
            expected.forEach { journal.markTimerFired(it.ref) }
            journal.markTimerFired(notDue.ref)
        }
    }
})
