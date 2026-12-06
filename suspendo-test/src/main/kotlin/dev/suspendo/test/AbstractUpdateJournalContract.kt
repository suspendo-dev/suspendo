package dev.suspendo.test

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.json.Json
import java.time.Instant
import java.util.UUID

/**
 * The canonical update journal contract (design notes D19) as a shared Kotest base:
 * every [UpdateJournal] backend (`InMemoryJournal`, `PostgresJournal`, `SqliteJournal`)
 * must satisfy these cases. Updates ride the D17 signal storage — consumption,
 * FIFO, dedup, and wait deadlines are pinned by [AbstractSignalJournalContract]; this
 * contract pins the D19 additions: the `expires_at` bound, the reply columns, and the
 * widened D20 reply lookup ([UpdateReplyLookup]) behind
 * [dev.suspendo.core.UpdateHandle.reply]'s poll.
 *
 * Payload comparisons use semantic JSON equality (D13) so normalizing backends
 * (Postgres `jsonb`) and verbatim backends (SQLite `TEXT`, in-memory) share one contract.
 * The payload contract is any `String?` (D13 amendment, issue #191): the two literal
 * round-trip cases pin that a plain-text update payload or reply, or one containing
 * U+0000, is stored and answered losslessly.
 *
 * The factory may return `null` when the backend is unavailable (e.g. no Docker daemon
 * for Postgres specs) — no cases register then.
 */
@Suppress("LongMethod") // single FunSpec contract registration block matching AbstractSignalJournalContract
public abstract class AbstractUpdateJournalContract(
    newJournal: () -> UpdateJournal?,
    markTerminal: suspend (UpdateJournal, WorkflowId, Boolean) -> Unit,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        val baseTime = Instant.parse("2026-01-01T00:00:00Z")

        fun newWorkflow(tag: String): WorkflowId = WorkflowId("upd-$tag-${UUID.randomUUID()}")

        test("an unknown update id answers Missing (the D20 vanished-after-seen contract)") {
            journal.lookupUpdateReply(newWorkflow("absent").hashCode().toLong()) shouldBe UpdateReplyLookup.Missing
        }

        test("an unconsumed (PENDING) update answers Awaiting: the row exists, the poll keeps waiting") {
            val wf = newWorkflow("pending")
            val sent = journal.sendUpdate(wf, "await", UPD_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting
        }

        test("early update persists as PENDING and is consumed by the earliest-claim at the wait") {
            val wf = newWorkflow("early")
            val ref = SignalWaitRef(wf, "manager-approval")

            val sent = journal.sendUpdate(wf, "manager-approval", UPD_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.listSignals(wf, "manager-approval").single().status shouldBe SignalStatus.PENDING
            journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting

            val resolved = journal.resolveOrRegisterWait(ref, "manager-approval", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            Json.parseToJsonElement(resolved.resolvedPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(UPD_PAYLOAD)
            journal.listSignals(wf, "manager-approval").single().status shouldBe SignalStatus.CONSUMED
        }

        test("multiple updates for the same (workflowId, updateName) are consumed in FIFO order") {
            val wf = newWorkflow("fifo")
            journal.sendUpdate(wf, "item", """{"seq":1}""").shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.sendUpdate(wf, "item", """{"seq":2}""").shouldBeInstanceOf<SendUpdateResult.Accepted>()

            val r1 = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w1"), "item", null, baseTime)
            val r2 = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w2"), "item", null, baseTime)
            listOf(
                Json.parseToJsonElement(r1.resolvedPayload.shouldNotBeNull()),
                Json.parseToJsonElement(r2.resolvedPayload.shouldNotBeNull()),
            ) shouldBe listOf("""{"seq":1}""", """{"seq":2}""").map(Json::parseToJsonElement)
        }

        test("idempotencyKey deduplicates across PENDING and consumed updates; Duplicate carries the original id") {
            val wf = newWorkflow("dedup")
            val ref = SignalWaitRef(wf, "webhook")

            val first = journal.sendUpdate(wf, "webhook", UPD_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            val dupPending = journal.sendUpdate(wf, "webhook", UPD_OTHER_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendUpdateResult.Duplicate>()
            dupPending.updateId shouldBe first.updateId
            dupPending.handle.updateId shouldBe first.updateId

            journal.resolveOrRegisterWait(ref, "webhook", deadline = null, now = baseTime)
                .status shouldBe SignalWaitStatus.RESOLVED
            val dupConsumed = journal.sendUpdate(wf, "webhook", UPD_OTHER_PAYLOAD, idempotencyKey = "evt-1")
                .shouldBeInstanceOf<SendUpdateResult.Duplicate>()
            dupConsumed.updateId shouldBe first.updateId

            // Distinct and null keys stay unrestricted
            journal.sendUpdate(wf, "webhook", UPD_OTHER_PAYLOAD, idempotencyKey = "evt-2")
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.sendUpdate(wf, "webhook", UPD_OTHER_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.listSignals(wf, "webhook").size shouldBe 3
        }

        test("an update past its expires_at is terminal: never consumed, never wakes a wait, later updates flow") {
            val wf = newWorkflow("expired")
            val ref = SignalWaitRef(wf, "payment")

            journal.sendUpdate(wf, "payment", UPD_PAYLOAD, expiresAt = baseTime.minusSeconds(60))
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            val waiting = journal.resolveOrRegisterWait(ref, "payment", deadline = null, now = baseTime)
            waiting.status shouldBe SignalWaitStatus.WAITING
            journal.pollDueSignalWaits(baseTime).map { it.ref } shouldNotContain ref

            // The expired row stays recorded (never dropped silently) and blocked from a later claim.
            // The fresh window is host-clock far-future so DB-clock backends (Postgres now()) agree.
            journal.listSignals(wf, "payment").single().status shouldBe SignalStatus.PENDING
            journal.sendUpdate(wf, "payment", UPD_OTHER_PAYLOAD, expiresAt = Instant.now().plusSeconds(3600))
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()
            val resolved = journal.resolveOrRegisterWait(ref, "payment", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            Json.parseToJsonElement(resolved.resolvedPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(UPD_OTHER_PAYLOAD)
            journal.listSignals(wf, "payment").map { it.status } shouldBe
                listOf(SignalStatus.PENDING, SignalStatus.CONSUMED)
        }

        test("reply is recorded once onto a resolved wait, first reply wins; absent or unresolved waits refuse") {
            val wf = newWorkflow("reply")
            val ref = SignalWaitRef(wf, "manager-approval")

            journal.recordUpdateReply(wf, "manager-approval", UPD_PAYLOAD) shouldBe UpdateReplyStatus.NO_WAIT

            journal.sendUpdate(wf, "manager-approval", UPD_PAYLOAD).shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.resolveOrRegisterWait(ref, "manager-approval", deadline = null, now = baseTime)
                .status shouldBe SignalWaitStatus.RESOLVED

            journal.recordUpdateReply(wf, "manager-approval", UPD_PAYLOAD) shouldBe UpdateReplyStatus.RECORDED
            journal.recordUpdateReply(wf, "manager-approval", UPD_OTHER_PAYLOAD) shouldBe
                UpdateReplyStatus.ALREADY_REPLIED

            journal.recordUpdateReply(wf, "never-awaited", UPD_PAYLOAD) shouldBe UpdateReplyStatus.NO_WAIT
        }

        test("reply lookup joins the consumed update to the replying wait across the full lifecycle") {
            val wf = newWorkflow("lookup")
            val ref = SignalWaitRef(wf, "manager-approval")
            val sent = journal.sendUpdate(wf, "manager-approval", UPD_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()

            // unconsumed: the row exists, the poll keeps waiting (D20 Awaiting)
            journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting

            journal.resolveOrRegisterWait(ref, "manager-approval", deadline = null, now = baseTime)
                .status shouldBe SignalWaitStatus.RESOLVED
            // consumed but not yet replied: still Awaiting (never a null record)
            journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting

            journal.recordUpdateReply(wf, "manager-approval", UPD_PAYLOAD) shouldBe UpdateReplyStatus.RECORDED
            val replied = journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
            replied.record.updateId shouldBe sent.updateId
            replied.record.workflowId shouldBe wf
            replied.record.waitName shouldBe "manager-approval"
            replied.record.repliedAt.shouldNotBeNull()
            Json.parseToJsonElement(replied.record.replyPayload.shouldNotBeNull()) shouldBe
                Json.parseToJsonElement(UPD_PAYLOAD)
        }

        test("a null reply round-trips cleanly and stays distinguishable from not-replied") {
            val wf = newWorkflow("null-reply")
            val ref = SignalWaitRef(wf, "ping")
            val sent = journal.sendUpdate(wf, "ping", null).shouldBeInstanceOf<SendUpdateResult.Accepted>()
            journal.resolveOrRegisterWait(ref, "ping", deadline = null, now = baseTime).status shouldBe
                SignalWaitStatus.RESOLVED
            journal.recordUpdateReply(wf, "ping", null) shouldBe UpdateReplyStatus.RECORDED

            val nullReply = journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
            nullReply.record.replyPayload.shouldBeNull()
            nullReply.record.repliedAt.shouldNotBeNull()
        }

        test("an update payload that is not JSON round-trips literally through consume and reply") {
            // D13 amendment (issue #191): the payload contract is any String?,
            // so a plain-text payload and reply must store and answer verbatim
            val wf = newWorkflow("non-json")
            val ref = SignalWaitRef(wf, "manager-approval")
            val sent = journal.sendUpdate(wf, "manager-approval", UPD_NON_JSON_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()

            val resolved = journal.resolveOrRegisterWait(ref, "manager-approval", deadline = null, now = baseTime)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            resolved.resolvedPayload shouldBe UPD_NON_JSON_PAYLOAD

            journal.recordUpdateReply(wf, "manager-approval", UPD_NON_JSON_REPLY) shouldBe UpdateReplyStatus.RECORDED
            val replied = journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
            replied.record.replyPayload shouldBe UPD_NON_JSON_REPLY
        }

        test("an update payload and reply containing U+0000 round-trip literally") {
            // U+0000 is unrepresentable in Postgres text/json — exact bytes back
            val wf = newWorkflow("nul")
            val ref = SignalWaitRef(wf, "ping")
            val sent = journal.sendUpdate(wf, "ping", UPD_NUL_PAYLOAD)
                .shouldBeInstanceOf<SendUpdateResult.Accepted>()

            journal.resolveOrRegisterWait(ref, "ping", deadline = null, now = baseTime).resolvedPayload shouldBe
                UPD_NUL_PAYLOAD
            journal.recordUpdateReply(wf, "ping", UPD_NUL_PAYLOAD) shouldBe UpdateReplyStatus.RECORDED
            journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
                .record.replyPayload shouldBe UPD_NUL_PAYLOAD
        }

        test("sendUpdate rejects workflows whose run-header is COMPLETED or FAILED without inserting a row") {
            val completedWf = newWorkflow("terminal-completed")
            markTerminal(journal, completedWf, true)
            journal.sendUpdate(completedWf, "approval", UPD_PAYLOAD) shouldBe
                SendUpdateResult.WorkflowAlreadyTerminal(completedWf)
            journal.listSignals(completedWf) shouldBe emptyList()

            val failedWf = newWorkflow("terminal-failed")
            markTerminal(journal, failedWf, false)
            journal.sendUpdate(failedWf, "approval", UPD_PAYLOAD) shouldBe
                SendUpdateResult.WorkflowAlreadyTerminal(failedWf)
            journal.listSignals(failedWf) shouldBe emptyList()

            // the shared dedup index is untouched by rejections
            journal.sendSignal(completedWf, "approval", UPD_PAYLOAD) shouldBe
                SendSignalResult.WorkflowAlreadyTerminal(completedWf)
        }
    }
})

private const val UPD_PAYLOAD = """{"question":"approve?","amount":42}"""
private const val UPD_OTHER_PAYLOAD = """{"question":"approve?","amount":43}"""
private const val UPD_NON_JSON_PAYLOAD = "approved"
private const val UPD_NON_JSON_REPLY = "yes"
private const val UPD_NUL_PAYLOAD = "before\u0000after"
