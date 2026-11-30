package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * The canonical journal protocol contract (design notes D3) as a shared
 * Kotest base: every backend [Journal] must satisfy these cases. Storage
 * backends subclass it with their journal factory — `PostgresJournal`
 * (issue #5), SQLite and friends — so the protocol stays pinned across
 * implementations instead of drifting per backend.
 *
 * Includes the timer cases (design notes D4): a backend that supports
 * durable sleeps must satisfy them too — the `Journal` interface declares
 * the timer operations, so every `Journal` implementation ends up here once
 * it overrides the defaults.
 */
public abstract class AbstractJournalContract(
    newJournal: () -> Journal,
) : FunSpec({

    val journal = newJournal()
    val ref = StepRef(WorkflowId("wf-1"), "charge")
    val timerDueAt = Instant.parse("2026-01-01T00:00:00Z")

    test("a step that was never journaled has no outcome") {
        journal.lookup(ref) shouldBe null
    }

    test("a completed step is returned exactly as recorded") {
        journal.markRunning(ref)
        journal.complete(ref, StepOutcome.Completed("""{"amount":42}"""))
        journal.lookup(ref) shouldBe StepOutcome.Completed("""{"amount":42}""")
    }

    test("duplicate completion never overwrites the recorded result") {
        // mirrors the transactional unique insert on (workflow_id, step_name)
        journal.complete(ref, StepOutcome.Completed("duplicate"))
        journal.lookup(ref) shouldBe StepOutcome.Completed("""{"amount":42}""")
    }

    test("a failed step is journaled with retryability") {
        val failRef = StepRef(WorkflowId("wf-1"), "notify")
        journal.fail(failRef, StepOutcome.Failed("smtp down", retryable = true))
        journal.lookup(failRef) shouldBe StepOutcome.Failed("smtp down", retryable = true, attempt = 1)
    }

    test("repeated failed attempts record the latest attempt count and retryability") {
        val retryRef = StepRef(WorkflowId("wf-1"), "retry-notify")
        journal.fail(retryRef, StepOutcome.Failed("timeout 1", retryable = true, attempt = 1))
        journal.lookup(retryRef) shouldBe StepOutcome.Failed("timeout 1", retryable = true, attempt = 1)
        journal.fail(retryRef, StepOutcome.Failed("timeout 2", retryable = false, attempt = 2))
        journal.lookup(retryRef) shouldBe StepOutcome.Failed("timeout 2", retryable = false, attempt = 2)
    }

    test("a completed re-attempt supersedes a failed record — failed is not terminal") {
        // retries require it: the next attempt's success replaces the failure
        val failRef = StepRef(WorkflowId("wf-2"), "charge")
        journal.fail(failRef, StepOutcome.Failed("gateway down", retryable = true))
        journal.complete(failRef, StepOutcome.Completed("attempt-2"))
        journal.lookup(failRef) shouldBe StepOutcome.Completed("attempt-2")
    }

    test("steps are unique per workflow, not globally") {
        val other = StepRef(WorkflowId("wf-3"), "charge")
        journal.lookup(other) shouldBe null
    }

    // — timer protocol (design notes D4): the durable-sleep record model.
    // Cases run on the shared journal instance in declaration order, so each
    // case consumes the timers it schedules — a later case can always assert
    // a clean poll. —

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
})
