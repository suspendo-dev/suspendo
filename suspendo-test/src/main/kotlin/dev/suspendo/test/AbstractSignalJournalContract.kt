package dev.suspendo.test

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

/**
 * The canonical signal journal contract (design notes D13/D17) as a shared Kotest base:
 * every [SignalJournal] backend (`InMemoryJournal`, `PostgresJournal`, `SqliteJournal`)
 * must satisfy these cases.
 *
 * Payload comparisons use semantic JSON equality (D13) so normalizing backends
 * (Postgres `jsonb`) and verbatim backends (SQLite `TEXT`, in-memory) share one
 * contract; byte-exact format assertions stay backend-specific. The payload
 * contract is any `String?` (D13 amendment, issue #191): the two literal
 * round-trip cases pin that a plain-text signal, or one containing U+0000, is
 * stored, consumed, and listed losslessly.
 *
 * The factory may return `null` when the backend is unavailable (e.g. no Docker daemon
 * for Postgres specs) — no cases register then.
 */
@Suppress("LongMethod") // single FunSpec contract registration block matching AbstractScheduleJournalContract
public abstract class AbstractSignalJournalContract(
    newJournal: () -> SignalJournal?,
    markTerminal: suspend (SignalJournal, WorkflowId, Boolean) -> Unit,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        val baseTime = Instant.parse("2026-01-01T00:00:00Z")

        fun newWorkflow(tag: String): WorkflowId = WorkflowId("sig-$tag-${UUID.randomUUID()}")

        test("an unrecorded signal wait has no record") {
            journal.lookupSignalWait(SignalWaitRef(newWorkflow("absent"), "approval")).shouldBeNull()
        }

        test("consume-after-send: wait registers WAITING, wakes on send, and resolves with semantic JSON payload") {
            val wf = newWorkflow("after-send")
            val ref = SignalWaitRef(wf, "manager-approval")

            val waiting = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = baseTime)
            waiting.status shouldBe SignalWaitStatus.WAITING
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldNotContain ref

            val sent = journal.sendSignal(wf, "approval", SIG_COMPACT_PAYLOAD, idempotencyKey = "req-1")
            val accepted = sent.shouldBeInstanceOf<SendSignalResult.Accepted>()

            // pollDueSignalWaits is read-only and at-least-once until consumed
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldContain ref
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldContain ref

            val resolved = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            Json.parseToJsonElement(resolved.resolvedPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SIG_COMPACT_PAYLOAD)
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldNotContain ref

            val signals = journal.listSignals(wf, "approval")
            signals.size shouldBe 1
            signals.single().signalId shouldBe accepted.signalId
            signals.single().status shouldBe SignalStatus.CONSUMED
            signals.single().consumedByWait shouldBe "manager-approval"
        }

        test("replay determinism: re-resolving a RESOLVED wait returns stored payload without consuming newer signals") {
            val wf = newWorkflow("replay")
            val ref = SignalWaitRef(wf, "approval")

            journal.sendSignal(wf, "approval", SIG_COMPACT_PAYLOAD)
            journal.sendSignal(wf, "approval", SIG_OTHER_PAYLOAD)

            val first = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = baseTime)
            first.status shouldBe SignalWaitStatus.RESOLVED

            val replay = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = baseTime.plusSeconds(60))
            replay.status shouldBe SignalWaitStatus.RESOLVED
            Json.parseToJsonElement(replay.resolvedPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SIG_COMPACT_PAYLOAD)

            val signals = journal.listSignals(wf, "approval")
            signals.map { it.status } shouldBe listOf(SignalStatus.CONSUMED, SignalStatus.PENDING)
        }

        test("early signal persists as PENDING and is consumed immediately when the wait registers") {
            val wf = newWorkflow("early")
            val ref = SignalWaitRef(wf, "payment")

            journal.sendSignal(wf, "payment", SIG_COMPACT_PAYLOAD).shouldBeInstanceOf<SendSignalResult.Accepted>()
            journal.listSignals(wf, "payment").single().status shouldBe SignalStatus.PENDING

            val resolved = journal.resolveOrRegisterWait(ref, "payment", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            Json.parseToJsonElement(resolved.resolvedPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(SIG_COMPACT_PAYLOAD)
            journal.listSignals(wf, "payment").single().status shouldBe SignalStatus.CONSUMED
        }

        test("idempotencyKey deduplicates across PENDING and CONSUMED signals while null keys stay unrestricted") {
            val wf = newWorkflow("dedup")
            val ref = SignalWaitRef(wf, "webhook")

            val first = journal.sendSignal(wf, "webhook", SIG_COMPACT_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendSignalResult.Accepted>()
            val dupPending = journal.sendSignal(wf, "webhook", SIG_OTHER_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendSignalResult.Duplicate>()
            dupPending.signalId shouldBe first.signalId

            // Consume the signal, then resend with the same idempotencyKey — still deduplicated
            journal.resolveOrRegisterWait(ref, "webhook", deadline = null, now = baseTime).status shouldBe SignalWaitStatus.RESOLVED
            val dupConsumed = journal.sendSignal(wf, "webhook", SIG_OTHER_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendSignalResult.Duplicate>()
            dupConsumed.signalId shouldBe first.signalId

            // Different key and null keys are accepted as distinct signals
            journal.sendSignal(wf, "webhook", SIG_OTHER_PAYLOAD, idempotencyKey = "evt-2")
                .shouldBeInstanceOf<SendSignalResult.Accepted>()
            journal.sendSignal(wf, "webhook", SIG_OTHER_PAYLOAD, idempotencyKey = null)
                .shouldBeInstanceOf<SendSignalResult.Accepted>()
            journal.sendSignal(wf, "webhook", SIG_OTHER_PAYLOAD, idempotencyKey = null)
                .shouldBeInstanceOf<SendSignalResult.Accepted>()

            journal.listSignals(wf, "webhook").size shouldBe 4
        }

        test("multiple signals for the same (workflowId, signalName) are delivered in strict FIFO order") {
            val wf = newWorkflow("fifo")
            val first = journal.sendSignal(wf, "item", """{"seq":1}""").shouldBeInstanceOf<SendSignalResult.Accepted>()
            val second = journal.sendSignal(wf, "item", """{"seq":2}""").shouldBeInstanceOf<SendSignalResult.Accepted>()
            val third = journal.sendSignal(wf, "item", """{"seq":3}""").shouldBeInstanceOf<SendSignalResult.Accepted>()
            (first.signalId < second.signalId && second.signalId < third.signalId) shouldBe true

            val r1 = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w1"), "item", null, baseTime)
            val r2 = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w2"), "item", null, baseTime)
            val r3 = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w3"), "item", null, baseTime)

            listOf(r1, r2, r3).map { Json.parseToJsonElement(it.resolvedPayload.shouldNotBeNull()) } shouldBe
                listOf("""{"seq":1}""", """{"seq":2}""", """{"seq":3}""").map(Json::parseToJsonElement)
            journal.listSignals(wf, "item").map { it.consumedByWait } shouldBe listOf("w1", "w2", "w3")
        }

        test("deadline wait pins deadline once, wakes on expiry, journals TIMED_OUT, and ignores late signals on replay") {
            val wf = newWorkflow("timeout")
            val ref = SignalWaitRef(wf, "approval")
            val deadline = baseTime.plusSeconds(300)

            val initial = journal.resolveOrRegisterWait(ref, "approval", deadline = deadline, now = baseTime)
            initial.status shouldBe SignalWaitStatus.WAITING
            initial.deadline shouldBe deadline

            // Replay before deadline never shifts the pinned deadline
            val beforeDeadline = journal.resolveOrRegisterWait(
                ref = ref,
                signalName = "approval",
                deadline = baseTime.plusSeconds(999),
                now = baseTime.plusSeconds(60),
            )
            beforeDeadline.status shouldBe SignalWaitStatus.WAITING
            beforeDeadline.deadline shouldBe deadline
            journal.pollDueSignalWaits(baseTime.plusSeconds(299)).map { it.ref } shouldNotContain ref

            // At deadline: poller wakes the wait, resolution journals TIMED_OUT
            journal.pollDueSignalWaits(deadline).map { it.ref } shouldContain ref
            val timedOut = journal.resolveOrRegisterWait(ref, "approval", deadline = deadline, now = deadline)
            timedOut.status shouldBe SignalWaitStatus.TIMED_OUT
            timedOut.resolvedPayload.shouldBeNull()
            journal.pollDueSignalWaits(deadline).map { it.ref } shouldNotContain ref

            // Late signal arrives after TIMED_OUT: replay stays TIMED_OUT and never consumes it
            journal.sendSignal(wf, "approval", SIG_COMPACT_PAYLOAD).shouldBeInstanceOf<SendSignalResult.Accepted>()
            val replay = journal.resolveOrRegisterWait(ref, "approval", deadline = deadline, now = deadline.plusSeconds(60))
            replay.status shouldBe SignalWaitStatus.TIMED_OUT
            journal.listSignals(wf, "approval").single().status shouldBe SignalStatus.PENDING
        }

        test("null signal payload round-trips cleanly as null") {
            val wf = newWorkflow("null-payload")
            val ref = SignalWaitRef(wf, "ping")

            journal.sendSignal(wf, "ping", null).shouldBeInstanceOf<SendSignalResult.Accepted>()
            val resolved = journal.resolveOrRegisterWait(ref, "ping", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            resolved.resolvedPayload.shouldBeNull()
        }

        test("a signal payload that is not JSON round-trips literally") {
            // D13 amendment (issue #191): the payload contract is any String?,
            // so a plain-text signal must store, consume, and list verbatim
            val wf = newWorkflow("non-json")
            val ref = SignalWaitRef(wf, "approval")

            journal.sendSignal(wf, "approval", SIG_NON_JSON_PAYLOAD).shouldBeInstanceOf<SendSignalResult.Accepted>()
            journal.listSignals(wf, "approval").single().payload shouldBe SIG_NON_JSON_PAYLOAD

            val resolved = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            resolved.resolvedPayload shouldBe SIG_NON_JSON_PAYLOAD
        }

        test("a signal payload containing U+0000 round-trips literally") {
            // U+0000 is unrepresentable in Postgres text/json — exact bytes back
            val wf = newWorkflow("nul")
            val ref = SignalWaitRef(wf, "ping")

            journal.sendSignal(wf, "ping", SIG_NUL_PAYLOAD).shouldBeInstanceOf<SendSignalResult.Accepted>()
            journal.listSignals(wf, "ping").single().payload shouldBe SIG_NUL_PAYLOAD
            journal.resolveOrRegisterWait(ref, "ping", deadline = null, now = baseTime).resolvedPayload shouldBe
                SIG_NUL_PAYLOAD
        }

        test("sendSignal rejects workflows whose run-header is COMPLETED or FAILED without inserting a row") {
            val completedWf = newWorkflow("terminal-completed")
            markTerminal(journal, completedWf, true)
            journal.sendSignal(completedWf, "approval", SIG_COMPACT_PAYLOAD) shouldBe
                SendSignalResult.WorkflowAlreadyTerminal(completedWf)
            journal.listSignals(completedWf) shouldBe emptyList()

            val failedWf = newWorkflow("terminal-failed")
            markTerminal(journal, failedWf, false)
            journal.sendSignal(failedWf, "approval", SIG_COMPACT_PAYLOAD) shouldBe
                SendSignalResult.WorkflowAlreadyTerminal(failedWf)
            journal.listSignals(failedWf) shouldBe emptyList()
        }

        test("signals are scoped per (workflowId, signalName)") {
            val wfA = newWorkflow("scope-a")
            val wfB = newWorkflow("scope-b")
            journal.sendSignal(wfA, "sig-x", SIG_COMPACT_PAYLOAD)

            val waitOtherName = SignalWaitRef(wfA, "wait-y")
            val waitOtherWf = SignalWaitRef(wfB, "wait-x")
            journal.resolveOrRegisterWait(waitOtherName, "sig-y", deadline = null, now = baseTime).status shouldBe
                SignalWaitStatus.WAITING
            journal.resolveOrRegisterWait(waitOtherWf, "sig-x", deadline = null, now = baseTime).status shouldBe
                SignalWaitStatus.WAITING
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldNotContain waitOtherName
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldNotContain waitOtherWf

            // Drain waiting rows so shared journals stay clean
            journal.sendSignal(wfA, "sig-y", null)
            journal.sendSignal(wfB, "sig-x", null)
            journal.resolveOrRegisterWait(waitOtherName, "sig-y", deadline = null, now = baseTime).status shouldBe
                SignalWaitStatus.RESOLVED
            journal.resolveOrRegisterWait(waitOtherWf, "sig-x", deadline = null, now = baseTime).status shouldBe
                SignalWaitStatus.RESOLVED
        }
    }
})

private const val SIG_COMPACT_PAYLOAD = """{"reviewer":"alice","approved":true}"""
private const val SIG_OTHER_PAYLOAD = """{"reviewer":"bob","approved":false}"""
private const val SIG_NON_JSON_PAYLOAD = "approved"
private const val SIG_NUL_PAYLOAD = "before\u0000after"
