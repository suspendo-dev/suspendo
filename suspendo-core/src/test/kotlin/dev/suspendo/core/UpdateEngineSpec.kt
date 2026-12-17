package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

private class JournalWithoutUpdates : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}


/**
 * Engine semantics for D19 updates-with-result (the thinnest layer over D17):
 * - early-update PENDING consumption without yielding
 * - consume-after-send with the YieldReason.Signal yield, replyUpdate journaling the reply
 * - no busy rejection: updates buffer as PENDING until the run's next await point
 * - idempotencyKey dedup — Duplicate carries the original id; both handles read one reply
 * - paired deadlines: workflow-side wait deadline pinned once (never shifted on replay),
 *   caller-side `UpdateHandle.reply` poll bound returning null on the injected clock
 * - expiry: an update past `expires_at` is terminal — never consumed by a later wait
 * - reply journaled across replay (first reply wins, every replay reads the same reply)
 * - terminal-run rejection and fail-fast on backends without UpdateJournal
 */
@Suppress("LongMethod") // single FunSpec registration block matching SignalEngineSpec
class UpdateEngineSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val wfId = WorkflowId("order-1")

    test("early update persists as PENDING and is consumed at the first await without yielding") {
        val journal = InMemoryJournal()
        Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        val verdict = Suspendo.workflow(wfId, journal) {
            val answer = awaitUpdate<String>("approve")
            replyUpdate("approve", "acked:$answer")
            answer
        }

        verdict shouldBe "yes"
        journal.listSignals(wfId, "approve").single().status shouldBe SignalStatus.CONSUMED
    }

    test("consume-after-send: yields at the await, buffers the update, wakes on send, journals the reply") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        var stepCalls = 0

        suspend fun runOrder(): String = Suspendo.workflow(wfId, journal, clock) {
            step("reserve") { stepCalls++; "\"reserved\"" }
            val answer = awaitUpdate<String>("manager-approval")
            replyUpdate("manager-approval", "noted:$answer")
            "shipped:$answer"
        }

        val yielded = shouldThrowExactly<WorkflowYieldedException> { runOrder() }
        yielded.reason shouldBe YieldReason.Signal(SignalWaitRef(wfId, "manager-approval"), "manager-approval")
        stepCalls shouldBe 1

        // no busy rejection (D19 hard part 2): the update buffers as PENDING until the
        // run's next await point — which here is the already-registered WAITING wait
        val sent = Suspendo.sendUpdate(journal, wfId, "manager-approval", "yes", idempotencyKey = "req-1")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        journal.listSignals(wfId, "manager-approval").single().status shouldBe SignalStatus.PENDING

        runOrder() shouldBe "shipped:yes"
        stepCalls shouldBe 1
        journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
            .record.replyPayload shouldBe "\"noted:yes\""
    }

    test("idempotencyKey dedups producer retries: Duplicate carries the original id and both handles share the reply") {
        val journal = InMemoryJournal()
        val first = Suspendo.sendUpdate(journal, wfId, "approve", "v1", idempotencyKey = "evt-42")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        val duplicate = Suspendo.sendUpdate(journal, wfId, "approve", "v2", idempotencyKey = "evt-42")
            .shouldBeInstanceOf<SendUpdateResult.Duplicate>()
        duplicate.updateId shouldBe first.updateId
        duplicate.handle.updateId shouldBe first.updateId

        Suspendo.workflow(wfId, journal) {
            val answer = awaitUpdate<String>("approve")
            replyUpdate("approve", "ack")
            answer
        } shouldBe "v1"

        first.handle.reply(Duration.ofSeconds(1), serializer<String>(), delayFn = {}) shouldBe "ack"
        duplicate.handle.reply(Duration.ofSeconds(1), serializer<String>(), delayFn = {}) shouldBe "ack"
        journal.listSignals(wfId, "approve").size shouldBe 1
    }

    test("workflow-side deadline pins once, journals TIMED_OUT, and returns null on every replay") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitUpdateOrNull<String>("manager-approval", timeout = 7.days)
            }
        }
        val expectedDeadline = start.plus(Duration.ofDays(7))
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.deadline shouldBe expectedDeadline

        // replay before the deadline never shifts the pinned deadline
        clock.advanceBy(Duration.ofDays(3))
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitUpdateOrNull<String>("manager-approval", timeout = 30.days)
            }
        }
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.deadline shouldBe expectedDeadline

        // past the deadline: TIMED_OUT journaled, null returned (including on future replays)
        clock.advanceBy(Duration.ofDays(5))
        Suspendo.workflow(wfId, journal, clock) {
            awaitUpdateOrNull<String>("manager-approval", timeout = 30.days)
        }.shouldBeNull()
        journal.lookupSignalWait(SignalWaitRef(wfId, "manager-approval"))?.status shouldBe SignalWaitStatus.TIMED_OUT

        // a late update is not silently consumed by the terminal wait
        Suspendo.sendUpdate(journal, wfId, "manager-approval", "late")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        Suspendo.workflow(wfId, journal, clock) {
            awaitUpdateOrNull<String>("manager-approval", timeout = 1.hours)
        }.shouldBeNull()
        journal.listSignals(wfId, "manager-approval").single().status shouldBe SignalStatus.PENDING
    }

    test("caller poll bound returns null on the injected clock without a real sleep, then the reply when it lands") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()

        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitUpdate<String>("approve")
            }
        }
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        // nothing consumed the update yet: the poll hits its bound and returns null (D19 hard part 4).
        // pacing advances the virtual clock — 30 s at 100 ms intervals, no real sleep
        val nothing = sent.handle.reply(
            Duration.ofSeconds(30),
            serializer<String>(),
            pollInterval = Duration.ofMillis(100),
            clock = clock,
            delayFn = { clock.advanceBy(it) },
        )
        nothing.shouldBeNull()

        // the run's next await point consumes the buffered update and journals the reply
        Suspendo.workflow(wfId, journal, clock) {
            val answer = awaitUpdate<String>("approve")
            replyUpdate("approve", "acked")
            answer
        }

        // the same poll now reads the journaled reply (the DBOS get_event shape)
        sent.handle.reply(
            Duration.ofSeconds(30),
            serializer<String>(),
            pollInterval = Duration.ofMillis(100),
            clock = clock,
            delayFn = { clock.advanceBy(it) },
        ) shouldBe "acked"
    }

    test("an update past expires_at is terminal: never consumed and never wakes the wait") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        Suspendo.sendUpdate(journal, wfId, "approve", "stale", expiresAt = start.plusSeconds(60))
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        clock.advanceBy(Duration.ofMinutes(5))
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) {
                awaitUpdateOrNull<String>("approve", timeout = 1.days)
            }
        }
        journal.lookupSignalWait(SignalWaitRef(wfId, "approve"))?.status shouldBe SignalWaitStatus.WAITING
        journal.listSignals(wfId, "approve").single().status shouldBe SignalStatus.PENDING
    }

    test("reply is journaled across replay: first reply wins and every replay reads the same reply") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val replies = AtomicInteger(0)

        suspend fun runOrder(): String = Suspendo.workflow(wfId, journal, clock) {
            val answer = awaitUpdateOrNull<String>("manager-approval", timeout = 7.days)
            if (answer == null) {
                "timed-out"
            } else {
                replyUpdate("manager-approval", "acked")
                replies.incrementAndGet()
                "done:$answer"
            }
        }

        shouldThrowExactly<WorkflowYieldedException> { runOrder() }
        val sent = Suspendo.sendUpdate(journal, wfId, "manager-approval", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        runOrder() shouldBe "done:yes"
        runOrder() shouldBe "done:yes"
        replies.get() shouldBe 2
        val record = journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>().record
        record.replyPayload shouldBe "\"acked\""
        record.repliedAt.shouldNotBeNull()
    }

    test("sendUpdate rejects terminal runs without inserting an orphaned update row") {
        val journal = InMemoryJournal()
        journal.markWorkflowCompleted(wfId)
        Suspendo.sendUpdate(journal, wfId, "approve", "yes") shouldBe
            SendUpdateResult.WorkflowAlreadyTerminal(wfId)
        journal.listSignals(wfId, "approve") shouldBe emptyList()
    }

    test("null reply is only decodable for nullable reply types (D7)") {
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate<String?>(journal, wfId, "approve", null)
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        Suspendo.workflow(wfId, journal) {
            val answer = awaitUpdate<String?>("approve")
            replyUpdate<String?>("approve", null)
            answer.shouldBeNull()
        }
        shouldThrowExactly<PayloadDecodeException> {
            sent.handle.reply(Duration.ofSeconds(1), serializer<String>(), delayFn = {})
        }
    }

    test("update-with-start arms on the raw journal: the four outcomes from the header state") {
        val journal = InMemoryJournal()
        // Omitted trailing defaults exercise the interface's default-argument bridges.
        val started = journal.sendUpdateWithStart(wfId, "work", """{"n":1}""")
        started.shouldBeInstanceOf<SendUpdateWithStartResult.Started>()

        // Header now RUNNING: a second start buffers; a shared idempotency key duplicates.
        val buffered = journal.sendUpdateWithStart(wfId, "work", """{"n":2}""", "k2")
        buffered.shouldBeInstanceOf<SendUpdateWithStartResult.Buffered>()
        val duplicate = journal.sendUpdateWithStart(wfId, "work", """{"n":3}""", "k2")
        duplicate.shouldBeInstanceOf<SendUpdateWithStartResult.Duplicate>()
        duplicate.updateId shouldBe buffered.updateId

        // Terminal header: the typed rejection.
        journal.markWorkflowCompleted(wfId)
        journal.sendUpdateWithStart(wfId, "work", null) shouldBe
            SendUpdateWithStartResult.WorkflowAlreadyTerminal(wfId)
    }

    test("update-with-start: the start arm runs the carried body in-process and consumes synchronously") {
        val journal = InMemoryJournal()
        var consumed: String? = null

        val started = Suspendo.sendUpdateWithStart(journal, wfId, "approve", "yes") {
            consumed = awaitUpdate<String>("approve")
            replyUpdate("approve", "acked:$consumed")
        }

        started.shouldBeInstanceOf<SendUpdateWithStartResult.Started>()
        consumed shouldBe "yes"
        // The reply is already durable when the entry returns — the just-inserted
        // PENDING row was consumed synchronously in-process, no poller round trip.
        journal.lookupUpdateReply(started.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
    }

    test("update-with-start: a body reaching an unresolved wait yields like every worker invocation") {
        val journal = InMemoryJournal()

        val yielded = shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.sendUpdateWithStart(journal, wfId, "wait-me", null as String?) {
                awaitUpdate<String>("nothing-pending") // no row at this name — registers WAITING and yields
            }
        }

        yielded.reason.shouldBeInstanceOf<YieldReason.Signal>()
        // The start committed before the yield — the caller is the run's first worker,
        // nothing parks in the caller's process (D24).
        journal.touchWorkflowHeader(wfId).shouldNotBeNull()
    }

    test("journals without UpdateJournal fail fast at every update surface") {
        val journal = JournalWithoutUpdates()
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.sendUpdate(journal, wfId, "approve", "yes")
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.sendUpdateWithStart(journal, wfId, "approve", "yes") { awaitUpdate<String>("approve") }
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(wfId, journal) { awaitUpdate<String>("approve") }
        }
        shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(wfId, journal) { replyUpdate("approve", "ack") }
        }
    }

    test("blank updateName and idempotencyKey are rejected before any journal write (D24 twin of D19)") {
        val journal = InMemoryJournal()
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.sendUpdateWithStart(journal, wfId, " ", "yes") { Unit }
        }
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.sendUpdateWithStart(journal, wfId, "approve", "yes", idempotencyKey = " ") { Unit }
        }
        // Nothing was started and nothing was inserted by the refused calls.
        journal.listSignals(wfId) shouldBe emptyList()
        journal.touchWorkflowHeader(wfId).shouldBeNull()
    }
})
