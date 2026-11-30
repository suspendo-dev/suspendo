package dev.suspendo.postgres

import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * The timer protocol contract cases (design notes D4) from the shared
 * `AbstractJournalContract` base in suspendo-test, run against a real
 * Postgres (Testcontainers; requires a Docker daemon — without one no tests
 * register and the build stays green, matching every spec in this module).
 *
 * Mirrored locally instead of subclassing the shared base on purpose: the
 * base's *step* cases assert payload bytes verbatim (`{"amount":42}`), which
 * `PostgresJournal` cannot satisfy — payloads are `jsonb`, and Postgres
 * normalizes the text form (`{"amount": 42}`) while preserving content. The
 * timer cases carry no payloads, so they pass byte-faithfully and are kept
 * here textually identical to the base (same ids, same instants, same
 * assertions, declaration-order execution on one shared journal) until a
 * timer-only contract base exists in suspendo-test to subclass directly.
 */
class PostgresJournalTimerContractSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)
        val timerDueAt = Instant.parse("2026-01-01T00:00:00Z")

        // Cases run on the shared journal instance in declaration order, so
        // each case consumes the timers it schedules — a later case can always
        // assert a clean poll (same protocol as AbstractJournalContract).

        test("a scheduled timer polls as due only once its deadline has passed") {
            val timer = TimerRef(WorkflowId("timer-1"), "remind")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.pollDueTimers(timerDueAt.minusSeconds(1)) shouldBe emptyList()
            journal.pollDueTimers(timerDueAt) shouldBe
                listOf(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
        }

        test("a fired timer is never polled again") {
            val timer = TimerRef(WorkflowId("timer-2"), "remind")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.markTimerFired(timer)
            journal.lookupTimer(timer) shouldBe TimerRecord(timer, timerDueAt, TimerStatus.FIRED)
            journal.pollDueTimers(timerDueAt) shouldBe emptyList()
        }

        test("marking an unknown timer is a no-op") {
            val timer = TimerRef(WorkflowId("timer-3"), "remind")
            journal.markTimerFired(timer)
            journal.lookupTimer(timer) shouldBe null
            journal.pollDueTimers(timerDueAt) shouldBe emptyList()
        }

        test("timers are unique per workflow, not globally") {
            val timer = TimerRef(WorkflowId("timer-4"), "remind")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            journal.lookupTimer(TimerRef(WorkflowId("timer-4-other"), "remind")) shouldBe null
            journal.markTimerFired(timer)
        }

        test("rescheduling the same timer ref replaces the record") {
            val timer = TimerRef(WorkflowId("timer-5"), "remind")
            journal.scheduleTimer(TimerRecord(timer, timerDueAt, TimerStatus.SCHEDULED))
            val rescheduled = TimerRecord(timer, timerDueAt.plusSeconds(60), TimerStatus.SCHEDULED)
            journal.scheduleTimer(rescheduled)
            journal.lookupTimer(timer) shouldBe rescheduled
            journal.markTimerFired(timer)
        }
    }
})
