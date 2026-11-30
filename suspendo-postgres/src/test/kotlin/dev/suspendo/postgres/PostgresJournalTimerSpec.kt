package dev.suspendo.postgres

import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * Timer scan semantics beyond the shared contract (design notes D4) on a real
 * Postgres (Testcontainers; requires a Docker daemon — without one no tests
 * register and the build stays green, matching every spec in this module):
 * the deterministic delivery order and the no-mutation scan, the D5
 * database-clock gate on delivery (the scan's claimed time alone can never
 * fire a timer Postgres has not confirmed due), the due-time boundary via
 * SQL-side timestamps, scheduled-then-crashed timers surviving a restart,
 * idempotent firing, and storage-level uniqueness of a timer ref.
 *
 * Every due time is written or shifted by Postgres `now()` via
 * [TestPostgres.shiftTimerDue] — no sleeps, no application-wall-time
 * arithmetic — and every scheduled timer is drained (fired) before its test
 * ends so other specs always scan a clean table.
 */
class PostgresJournalTimerSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)
        val dueAt = Instant.parse("2026-01-01T00:00:00Z")
        val hour = 3600L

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
            journal.markTimerFired(notDue.ref)
        }

        test("a scan ahead of the database clock cannot fire a timer Postgres has not confirmed due") {
            val timer = TimerRef(WorkflowId("wf-t-gate"), "remind")
            journal.scheduleTimer(TimerRecord(timer, dueAt, TimerStatus.SCHEDULED))
            TestPostgres.shiftTimerDue(timer, hour) // due_at = now() + 1h, owned by the database clock

            // a scan claiming to be a year ahead is still gated by Postgres now()
            val farAheadScan = Instant.now().plusSeconds(hour * 24 * 365)
            journal.pollDueTimers(farAheadScan) shouldBe emptyList()
            TestPostgres.storedTimer(timer).status shouldBe TimerStatus.SCHEDULED.name
            journal.markTimerFired(timer)
        }

        test("due-time boundary: the gate opens exactly when the database clock passes due_at") {
            val timer = TimerRef(WorkflowId("wf-t-boundary"), "remind")
            journal.scheduleTimer(TimerRecord(timer, dueAt, TimerStatus.SCHEDULED))
            TestPostgres.shiftTimerDue(timer, -1) // due_at = now() - 1s, owned by the database clock

            // the protocol gate: a scan behind the deadline delivers nothing
            journal.pollDueTimers(Instant.now().minusSeconds(hour)) shouldBe emptyList()
            // the boundary itself: at a scan time past the deadline Postgres delivers
            val delivered = journal.pollDueTimers(Instant.now())
            delivered.map { it.ref } shouldBe listOf(timer)
            delivered.single().status shouldBe TimerStatus.SCHEDULED
            journal.markTimerFired(timer)
        }

        test("a timer scheduled before a crash is found by a fresh journal after restart") {
            val timer = TimerRef(WorkflowId("wf-t-restart"), "remind")
            journal.scheduleTimer(TimerRecord(timer, dueAt, TimerStatus.SCHEDULED))
            TestPostgres.shiftTimerDue(timer, -1) // it came due while the process was down

            val restarted = PostgresJournal(TestPostgres.dataSource) // fresh instance, as after a crash
            val delivered = restarted.pollDueTimers(Instant.now())
            delivered.map { it.ref } shouldBe listOf(timer)
            restarted.markTimerFired(timer)
            // the original journal instance sees the same consumed record
            journal.lookupTimer(timer) shouldBe TimerRecord(timer, delivered.single().dueAt, TimerStatus.FIRED)
        }

        test("markTimerFired is idempotent — firing twice keeps the record consumed") {
            val timer = TimerRef(WorkflowId("wf-t-idempotent"), "remind")
            journal.scheduleTimer(TimerRecord(timer, dueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
            journal.markTimerFired(timer)
            journal.pollDueTimers(dueAt) shouldBe emptyList()
            journal.lookupTimer(timer) shouldBe TimerRecord(timer, dueAt, TimerStatus.FIRED)
        }

        test("rescheduling replaces the record — exactly one row per timer ref at the storage level") {
            val timer = TimerRef(WorkflowId("wf-t-unique"), "remind")
            journal.scheduleTimer(TimerRecord(timer, dueAt, TimerStatus.SCHEDULED))
            val rescheduled = TimerRecord(timer, dueAt.plusSeconds(120), TimerStatus.SCHEDULED)
            journal.scheduleTimer(rescheduled)
            TestPostgres.timerRowCount(timer) shouldBe 1
            journal.lookupTimer(timer) shouldBe rescheduled
            journal.markTimerFired(timer)
        }
    }
})
