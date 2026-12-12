package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.Serializable
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration as KotlinDuration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.toKotlinDuration

@Serializable
private data class ApprovalDecision(val approved: Boolean, val reviewer: String)

private class JournalWithoutSignals : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}


/**
 * Engine and poller semantics for D17 signals:
 * - consume-after-send with YieldReason.Signal + replay skipping completed steps
 * - early-signal PENDING consumption without yielding
 * - idempotency-key deduplication
 * - FIFO delivery across sequential waits on the same (workflowId, signalName)
 * - bounded waits (`awaitSignalOrNull` with timeout and deadline) → TIMED_OUT → null on replay
 * - terminal-run rejection (COMPLETED / FAILED)
 * - D7 codec decoding + PayloadDecodeException on drift or null-for-non-nullable
 * - SignalPoller wakeup on arrival and deadline expiry under virtual time
 * - fail-fast UnsupportedOperationException on backends without SignalJournal
 */
@Suppress("LongMethod") // single FunSpec registration block matching ScheduleEngineSpec / SideEffectEngineSpec
class SignalEngineSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val wfId = WorkflowId("expense-1")

    test("consume-after-send: yields with YieldReason.Signal, resumes after sendSignal, skips earlier steps") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        var notifyCalls = 0
        var disburseCalls = 0

        suspend fun runExpense(): String = Suspendo.workflow(wfId, journal, clock) {
            step("notify-reviewer") { notifyCalls++; "\"notified\"" }
            val decision = awaitSignal<ApprovalDecision>("manager-approval")
            step("disburse") { disburseCalls++; "\"${decision.reviewer}:${decision.approved}\"" }
            "${decision.reviewer}:${decision.approved}"
        }

        val yielded = shouldThrowExactly<WorkflowYieldedException> { runExpense() }
        yielded.workflowId shouldBe wfId
        yielded.timer.shouldBeNull()
        yielded.reason shouldBe YieldReason.Signal(SignalWaitRef(wfId, "manager-approval"), "manager-approval")
        notifyCalls shouldBe 1
        disburseCalls shouldBe 0

        val sent = Suspendo.sendSignal(
            journal = journal,
            workflowId = wfId,
            signalName = "manager-approval",
            payload = ApprovalDecision(approved = true, reviewer = "alice"),
            idempotencyKey = "req-1",
        )
        sent.shouldBeInstanceOf<SendSignalResult.Accepted>()

        runExpense() shouldBe "alice:true"
        notifyCalls shouldBe 1
        disburseCalls shouldBe 1
    }

    test("early signal persists as PENDING and is consumed immediately without yielding") {
        val journal = InMemoryJournal()
        Suspendo.sendSignal(
            journal = journal,
            workflowId = wfId,
            signalName = "approval",
            payload = ApprovalDecision(approved = false, reviewer = "carol"),
        ).shouldBeInstanceOf<SendSignalResult.Accepted>()

        val result = Suspendo.workflow(wfId, journal) {
            awaitSignal<ApprovalDecision>("wait-approval", signalName = "approval")
        }

        result shouldBe ApprovalDecision(approved = false, reviewer = "carol")
        journal.listSignals(wfId, "approval").single().status shouldBe SignalStatus.CONSUMED
    }

    test("idempotencyKey deduplicates producer retries without enqueueing a second signal") {
        val journal = InMemoryJournal()
        val first = Suspendo.sendSignal(journal, wfId, "webhook", "v1", idempotencyKey = "evt-42")
            .shouldBeInstanceOf<SendSignalResult.Accepted>()
        val second = Suspendo.sendSignal(journal, wfId, "webhook", "v2", idempotencyKey = "evt-42")
            .shouldBeInstanceOf<SendSignalResult.Duplicate>()
        second.signalId shouldBe first.signalId

        val received = Suspendo.workflow(wfId, journal) { awaitSignal<String>("webhook") }
        received shouldBe "v1"
        journal.listSignals(wfId, "webhook").size shouldBe 1
    }

    test("FIFO order across multiple signals consumed by sequential waits on the same signalName") {
        val journal = InMemoryJournal()
        Suspendo.sendSignal(journal, wfId, "item", 10)
        Suspendo.sendSignal(journal, wfId, "item", 20)
        Suspendo.sendSignal(journal, wfId, "item", 30)

        val result = Suspendo.workflow(wfId, journal) {
            val a = awaitSignal<Int>("item-1", signalName = "item")
            val b = awaitSignal<Int>("item-2", signalName = "item")
            val c = awaitSignal<Int>("item-3", signalName = "item")
            listOf(a, b, c)
        }

        result shouldBe listOf(10, 20, 30)
    }

    test("awaitSignalOrNull pins deadline, journals TIMED_OUT on expiry, and returns null on replay") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignalOrNull<ApprovalDecision>("manager-approval", timeout = 7.days)
            }
        }
        val expectedDeadline = start.plus(Duration.ofDays(7))
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.deadline shouldBe expectedDeadline

        // Replay before deadline yields again without moving the pinned deadline
        clock.advanceBy(Duration.ofDays(3))
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignalOrNull<ApprovalDecision>("manager-approval", timeout = 7.days)
            }
        }
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.deadline shouldBe expectedDeadline

        // Advance to deadline: journals TIMED_OUT and returns null
        clock.advanceBy(Duration.ofDays(4))
        val timedOutResult = Suspendo.workflow(wfId, journal, clock) {
            awaitSignalOrNull<ApprovalDecision>("manager-approval", timeout = 7.days)
        }
        timedOutResult.shouldBeNull()
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.status shouldBe SignalWaitStatus.TIMED_OUT

        // Late signal arrives after timeout: replay stays null and never consumes the late signal
        Suspendo.sendSignal(journal, wfId, "manager-approval", ApprovalDecision(true, "late"))
        val replayResult = Suspendo.workflow(wfId, journal, clock) {
            awaitSignalOrNull<ApprovalDecision>("manager-approval", timeout = 7.days)
        }
        replayResult.shouldBeNull()
        journal.listSignals(wfId, "manager-approval").single().status shouldBe SignalStatus.PENDING
    }

    test("awaitSignalOrNull supports explicit deadline, zero timeout, infinite timeout, and rejects negative timeout") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val deadline = start.plusSeconds(60)

        // Explicit deadline overload
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignalOrNull<String>("explicit", deadline = deadline)
            }
        }
        clock.advanceBy(Duration.ofSeconds(60))
        Suspendo.workflow(wfId, journal, clock) {
            awaitSignalOrNull<String>("explicit", deadline = deadline)
        }.shouldBeNull()

        // Zero timeout returns null immediately when no signal is pending
        Suspendo.workflow(wfId, journal, clock) {
            awaitSignalOrNull<String>("poll-empty", timeout = KotlinDuration.ZERO)
        }.shouldBeNull()

        // Infinite timeout registers a null deadline and yields
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignalOrNull<String>("unbounded", timeout = KotlinDuration.INFINITE)
            }
        }
        journal.lookupSignalWait(SignalWaitRef(wfId, "unbounded"))?.deadline.shouldBeNull()

        // Negative timeout fails fast
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignalOrNull<String>("bad", timeout = (-1).hours)
            }
        }
    }

    test("sendSignal rejects terminal workflows (COMPLETED and FAILED) while allowing headerless runs") {
        val journal = InMemoryJournal()
        val completed = WorkflowId("wf-done")
        val failed = WorkflowId("wf-failed")
        journal.markWorkflowCompleted(completed)
        journal.markWorkflowFailed(failed)

        Suspendo.sendSignal(journal, completed, "approval", "yes") shouldBe
            SendSignalResult.WorkflowAlreadyTerminal(completed)
        Suspendo.sendSignal(journal, failed, "approval", "yes") shouldBe
            SendSignalResult.WorkflowAlreadyTerminal(failed)
        Suspendo.sendSignal(journal, WorkflowId("wf-not-started"), "approval", "yes")
            .shouldBeInstanceOf<SendSignalResult.Accepted>()
    }

    test("D7 codec contract: malformed payload or null-for-non-nullable throws PayloadDecodeException; nullable round-trips") {
        val journal = InMemoryJournal()

        // Malformed payload (raw journal string incompatible with ApprovalDecision)
        journal.sendSignal(wfId, "drift", """{"wrongField":1}""")
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wfId, journal) {
                awaitSignal<ApprovalDecision>("drift")
            }
        }

        // Null payload into non-nullable T throws PayloadDecodeException
        Suspendo.sendSignal<String?>(journal, wfId, "null-nonnull", null)
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wfId, journal) {
                awaitSignal<ApprovalDecision>("null-nonnull")
            }
        }

        // Null payload into nullable T? succeeds and returns null
        Suspendo.sendSignal<String?>(journal, wfId, "null-ok", null)
        Suspendo.workflow(wfId, journal) {
            awaitSignal<String?>("null-ok")
        }.shouldBeNull()
    }

    test("awaitSignal inside a step propagates WorkflowYieldedException without journaling a step failure") {
        val journal = InMemoryJournal()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal) {
                step("wait-step") {
                    awaitSignal<String>("approval")
                }
            }
        }
        journal.lookup(StepRef(wfId, "wait-step")).shouldBeNull()
    }

    test("SignalPoller wakes waiting workflows on signal arrival and deadline expiry under virtual time") {
        runTest {
            val clock = VirtualClock(startAt = start)
            val journal = InMemoryJournal()
            var finalDecision: ApprovalDecision? = null
            var timeoutOutcome: String? = null
            val wfApprove = WorkflowId("wf-poller-approve")
            val wfTimeout = WorkflowId("wf-poller-timeout")

            suspend fun runApprove() {
                finalDecision = Suspendo.workflow(wfApprove, journal, clock) {
                    awaitSignal<ApprovalDecision>("approval")
                }
            }

            suspend fun runTimeout() {
                val decision = Suspendo.workflow(wfTimeout, journal, clock) {
                    awaitSignalOrNull<ApprovalDecision>("approval", timeout = 1.hours)
                }
                timeoutOutcome = if (decision == null) "escalated" else "approved"
            }

            shouldThrowExactly<WorkflowYieldedException> { runApprove() }
            shouldThrowExactly<WorkflowYieldedException> { runTimeout() }

            val scanInterval = Duration.ofMinutes(10)
            val poller = SignalPoller(journal, clock, scanInterval) { wait ->
                when (wait.ref.workflowId) {
                    wfApprove -> runApprove()
                    wfTimeout -> runTimeout()
                }
            }
            val job = poller.start(this)
            runCurrent()
            finalDecision.shouldBeNull()
            timeoutOutcome.shouldBeNull()

            // Send signal to wfApprove and advance one poller tick
            Suspendo.sendSignal(journal, wfApprove, "approval", ApprovalDecision(true, "dana"))
            advanceTimeBy(scanInterval.toKotlinDuration())
            runCurrent()
            finalDecision shouldBe ApprovalDecision(true, "dana")
            timeoutOutcome.shouldBeNull()

            // Advance virtual clock past wfTimeout's 1-hour deadline and trigger scan
            clock.advanceBy(Duration.ofHours(1))
            advanceTimeBy(scanInterval.toKotlinDuration())
            runCurrent()
            timeoutOutcome shouldBe "escalated"

            job.cancelAndJoin()
        }
    }

    test("backends without SignalJournal fail fast with UnsupportedOperationException") {
        val plain = JournalWithoutSignals()
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.sendSignal(plain, wfId, "approval", "yes")
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(wfId, plain) { awaitSignal<String>("approval") }
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(wfId, plain) { awaitSignalOrNull<String>("approval", timeout = 1.hours) }
        }
        shouldThrowExactly<UnsupportedOperationException> {
            SignalPoller(plain) {}
        }
        shouldThrowExactly<IllegalArgumentException> {
            SignalPoller(InMemoryJournal(), scanInterval = Duration.ZERO) {}
        }
    }

    test("calling awaitSignal on a wait already TIMED_OUT fails loudly with IllegalStateException") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        Suspendo.workflow(wfId, journal, clock) {
            awaitSignalOrNull<String>("approval", timeout = KotlinDuration.ZERO)
        }.shouldBeNull()

        shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitSignal<String>("approval")
            }
        }
    }
})
