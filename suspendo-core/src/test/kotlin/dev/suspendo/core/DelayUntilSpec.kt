package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration
import java.time.Instant

/**
 * Durable sleep semantics ([WorkflowContext.delayUntil], design notes D4).
 * Every test drives the engine with a [VirtualClock] — a durable sleep never
 * parks a coroutine and never sleeps for real.
 */
class DelayUntilSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val workflowId = WorkflowId("wf-1")
    val day = Duration.ofHours(24)

    test("delayUntil appends a timer record and ends the invocation without parking") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        val yielded = shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) {
                delayUntil("remind", day)
            }
        }

        yielded.workflowId shouldBe workflowId
        yielded.timer shouldBe TimerRef(workflowId, "remind")
        journal.lookupTimer(TimerRef(workflowId, "remind")) shouldBe
            TimerRecord(TimerRef(workflowId, "remind"), start.plus(day), TimerStatus.SCHEDULED)
    }

    test("a replay before the deadline yields again without re-scheduling") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", day) }
        }
        clock.advanceBy(Duration.ofHours(1))

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", day) }
        }

        // the original record stands — a replay never moves the deadline
        journal.lookupTimer(TimerRef(workflowId, "remind")) shouldBe
            TimerRecord(TimerRef(workflowId, "remind"), start.plus(day), TimerStatus.SCHEDULED)
    }

    test("a resumed run continues past the sleep once the deadline has passed") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", day) }
        }
        clock.advanceBy(day)

        val result = Suspendo.workflow(workflowId, journal, clock) {
            delayUntil("remind", day)
            "past-the-sleep"
        }

        result shouldBe "past-the-sleep"
        journal.lookupTimer(TimerRef(workflowId, "remind")) shouldBe
            TimerRecord(TimerRef(workflowId, "remind"), start.plus(day), TimerStatus.FIRED)
    }

    test("timer records survive a crash: the restarted run skips completed steps and continues") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        var beforeAttempts = 0
        var afterAttempts = 0

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) {
                step("before") { beforeAttempts++; "B" }
                delayUntil("remind", day)
                step("after") { afterAttempts++; "A" }
            }
        }
        clock.advanceBy(day) // the deadline passes while the run is down

        val result = Suspendo.workflow(workflowId, journal, clock) {
            val before = step("before") { beforeAttempts++; "B" }
            delayUntil("remind", day)
            val after = step("after") { afterAttempts++; "A" }
            before + after
        }

        result shouldBe "BA"
        beforeAttempts shouldBe 1 // completed before the sleep: skipped on resume
        afterAttempts shouldBe 1 // slept through: ran once after the wake-up
    }

    test("a consumed timer stays consumed on further replays") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", day) }
        }
        clock.advanceBy(day)
        Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", day) }

        val result = Suspendo.workflow(workflowId, journal, clock) {
            delayUntil("remind", day)
            "again"
        }

        result shouldBe "again" // FIRED record: continues, never yields again
        journal.lookupTimer(TimerRef(workflowId, "remind")) shouldBe
            TimerRecord(TimerRef(workflowId, "remind"), start.plus(day), TimerStatus.FIRED)
    }

    test("a zero duration continues immediately without scheduling a timer") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        val result = Suspendo.workflow(workflowId, journal, clock) {
            delayUntil("remind", Duration.ZERO)
            "now"
        }

        result shouldBe "now"
        journal.lookupTimer(TimerRef(workflowId, "remind")) shouldBe null
    }

    test("a negative duration fails fast") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        val thrown = shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(workflowId, journal, clock) { delayUntil("remind", Duration.ofHours(-1)) }
        }

        thrown.message shouldBe "delayUntil duration must not be negative, was PT-1H"
    }

    test("a duplicate timer name in one invocation fails fast") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        val thrown = shouldThrowExactly<DuplicateTimerException> {
            Suspendo.workflow(workflowId, journal, clock) {
                delayUntil("remind", Duration.ZERO) // continues immediately
                delayUntil("remind", Duration.ZERO)
            }
        }

        thrown.timerName shouldBe "remind"
    }

    test("a durable sleep inside a step propagates the yield without journaling a failure") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(workflowId, journal, clock) {
                step("sleepy") {
                    delayUntil("remind", Duration.ofHours(1))
                    null
                }
            }
        }

        journal.lookup(StepRef(workflowId, "sleepy")) shouldBe null
    }
})
