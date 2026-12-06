package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import java.time.Duration
import java.time.Instant
import kotlin.time.toKotlinDuration

/**
 * Timer poller semantics ([TimerPoller], design notes D4): scans deliver
 * exactly the due timers, never claim them (at-least-once), and the resumed
 * run continues past its sleep. All time — clock and scan loop — is virtual.
 */
class TimerPollerSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")

    test("a scan delivers exactly the timers due at the clock's current time") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val due = TimerRecord(TimerRef(WorkflowId("wf-due"), "remind"), start.plusSeconds(3600), TimerStatus.SCHEDULED)
        val future = TimerRecord(TimerRef(WorkflowId("wf-future"), "remind"), start.plusSeconds(18000), TimerStatus.SCHEDULED)
        val consumed = TimerRecord(TimerRef(WorkflowId("wf-fired"), "remind"), start, TimerStatus.FIRED)
        journal.scheduleTimer(due)
        journal.scheduleTimer(future)
        journal.scheduleTimer(consumed)

        val poller = TimerPoller(journal, clock, Duration.ofHours(1)) { }
        clock.advanceBy(Duration.ofHours(2))

        poller.pollOnce() shouldBe listOf(due)
    }

    test("a due timer is delivered again until its run consumes it — at-least-once") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val ref = TimerRef(WorkflowId("wf-due"), "remind")
        journal.scheduleTimer(TimerRecord(ref, start.plusSeconds(3600), TimerStatus.SCHEDULED))
        val poller = TimerPoller(journal, clock, Duration.ofHours(1)) { }
        clock.advanceBy(Duration.ofHours(2))

        poller.pollOnce() shouldBe journal.pollDueTimers(clock.now()) // delivered
        poller.pollOnce() shouldBe journal.pollDueTimers(clock.now()) // not consumed: delivered again

        // the resumed run consumes the timer by passing its delayUntil
        Suspendo.workflow(WorkflowId("wf-due"), journal, clock) {
            delayUntil("remind", Duration.ofHours(1))
        }
        poller.pollOnce() shouldBe emptyList()
    }

    test("resuming a due timer re-invokes the workflow, which continues past its sleep") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        var resumedResult: String? = null
        val poller = TimerPoller(journal, clock, Duration.ofHours(1)) { record ->
            resumedResult = Suspendo.workflow(record.ref.workflowId, journal, clock) {
                val before = step("before") { "B" }
                delayUntil(record.ref.name, Duration.ofHours(1))
                val after = step("after") { "A" }
                before + after
            }
        }

        // first invocation: completes "before", then sleeps and yields
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(WorkflowId("wf-e2e"), journal, clock) {
                step("before") { "B" }
                delayUntil("remind", Duration.ofHours(1))
                step("after") { "A" }
            }
        }
        clock.advanceBy(Duration.ofHours(1)) // deadline passes; "before" stays completed

        poller.pollOnce()

        resumedResult shouldBe "BA" // the sleep is over; the run continued past it
        journal.lookupTimer(TimerRef(WorkflowId("wf-e2e"), "remind")) shouldBe
            TimerRecord(TimerRef(WorkflowId("wf-e2e"), "remind"), start.plusSeconds(3600), TimerStatus.FIRED)
        poller.pollOnce() shouldBe emptyList() // consumed: the scan never re-delivers
    }

    test("the scan loop polls on the injected interval until cancelled — virtual time only") {
        runTest {
            val clock = VirtualClock(startAt = start)
            val journal = InMemoryJournal()
            val ref = TimerRef(WorkflowId("wf-loop"), "remind")
            val due = TimerRecord(ref, start.plusSeconds(7200), TimerStatus.SCHEDULED)
            journal.scheduleTimer(due)
            val resumed = mutableListOf<TimerRecord>()
            val poller = TimerPoller(journal, clock, Duration.ofHours(1)) { resumed.add(it) }

            val job = poller.start(backgroundScope)
            runCurrent() // initial scan: nothing due yet
            resumed shouldBe emptyList()

            clock.advanceBy(Duration.ofHours(3)) // deadline passes between scans
            advanceTimeBy(Duration.ofHours(1).toKotlinDuration()) // the next scan fires on the interval
            runCurrent() // advanceTimeBy stops short of tasks scheduled exactly at the target

            resumed shouldBe listOf(due)
            job.cancelAndJoin()
        }
    }
})
