package dev.suspendo.sqlite

import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * Timer scan semantics beyond the shared contract (design notes D4): the
 * deterministic delivery order, the no-mutation scan (a due timer stays
 * SCHEDULED until its run consumes it — delivery is at-least-once), and fired
 * timers leaving the delivery list.
 */
class SqliteJournalTimerSpec : FunSpec({

    val journal = SqliteJournal("jdbc:sqlite::memory:")
    val dueAt = Instant.parse("2026-01-01T00:00:00Z")

    test("due timers deliver in due-time, workflow, name order — and the scan never mutates") {
        val late = TimerRecord(TimerRef(WorkflowId("wf-t-order-b"), "remind"), dueAt.plusSeconds(60), TimerStatus.SCHEDULED)
        val sameTimeSecond = TimerRecord(TimerRef(WorkflowId("wf-t-order-b"), "aaa"), dueAt, TimerStatus.SCHEDULED)
        val sameTimeFirst = TimerRecord(TimerRef(WorkflowId("wf-t-order-a"), "remind"), dueAt, TimerStatus.SCHEDULED)
        val notDue = TimerRecord(TimerRef(WorkflowId("wf-t-order-c"), "remind"), dueAt.plusSeconds(3600), TimerStatus.SCHEDULED)
        listOf(late, notDue, sameTimeSecond, sameTimeFirst).forEach { journal.scheduleTimer(it) }

        // at `dueAt` only the two same-deadline timers are due; `late` is not
        journal.pollDueTimers(dueAt) shouldBe listOf(sameTimeFirst, sameTimeSecond)
        // one minute later all three are due — in due-time, workflow, name order
        val expected = listOf(sameTimeFirst, sameTimeSecond, late)
        journal.pollDueTimers(dueAt.plusSeconds(60)) shouldBe expected
        // a repeated scan re-delivers — the scan never mutates
        journal.pollDueTimers(dueAt.plusSeconds(60)) shouldBe expected
        // drain: consume what was delivered so later scans start clean
        expected.forEach { journal.markTimerFired(it.ref) }
    }

    test("a fired timer leaves the delivery list even once its deadline has passed") {
        val ref = TimerRef(WorkflowId("wf-t-fired"), "remind")
        journal.scheduleTimer(TimerRecord(ref, dueAt, TimerStatus.SCHEDULED))
        journal.markTimerFired(ref)
        journal.pollDueTimers(dueAt) shouldBe emptyList()
        journal.lookupTimer(ref) shouldBe TimerRecord(ref, dueAt, TimerStatus.FIRED)
    }
})
