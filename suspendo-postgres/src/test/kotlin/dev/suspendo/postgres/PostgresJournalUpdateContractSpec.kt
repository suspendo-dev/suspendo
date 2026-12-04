package dev.suspendo.postgres

import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.Suspendo
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.WorkflowYieldedException
import dev.suspendo.core.YieldReason
import dev.suspendo.test.AbstractUpdateJournalContract
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Shared [AbstractUpdateJournalContract] (D19) against real Postgres (Testcontainers)
 * plus Postgres-specific invariants: the DB-clock gate on `expires_at`, and the
 * end-to-end update round trip — yield → [Suspendo.sendUpdate] → [SignalPoller] wakeup →
 * [Suspendo.workflow] replay replies via replyUpdate → [dev.suspendo.core.UpdateHandle.reply]
 * polls the durable reply column on real Postgres.
 */
class PostgresJournalUpdateContractSpec : AbstractUpdateJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    markTerminal = { journal, workflowId, completed ->
        val pg = journal as PostgresJournal
        if (completed) pg.markWorkflowCompleted(workflowId) else pg.markWorkflowFailed(workflowId)
    },
) {
    init {
        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("DB-clock gate: an update is consumable inside its expires_at window and terminal past it") {
                val wf = WorkflowId("upd-pg-expiry-${UUID.randomUUID()}")
                val ref = SignalWaitRef(wf, "payment")

                journal.sendUpdate(wf, "payment", """{"amount":42}""", expiresAt = Instant.now().plusSeconds(3600))
                    .shouldBeInstanceOf<SendUpdateResult.Accepted>()
                journal.resolveOrRegisterWait(ref, "payment", deadline = null, now = Instant.now())
                    .status shouldBe SignalWaitStatus.RESOLVED

                // Postgres shifts the second update's window into the past: never consumed by w3
                val second = journal.sendUpdate(wf, "payment", """{"amount":43}""")
                    .shouldBeInstanceOf<SendUpdateResult.Accepted>()
                TestPostgres.shiftUpdateExpiry(second.updateId, -60)
                val blocked = journal.resolveOrRegisterWait(SignalWaitRef(wf, "w3"), "payment", null, Instant.now())
                blocked.status shouldBe SignalWaitStatus.WAITING
                journal.pollDueSignalWaits(Instant.now()).map { it.ref } shouldNotContain SignalWaitRef(wf, "w3")
                journal.listSignals(wf, "payment").map { it.status } shouldBe
                    listOf(SignalStatus.CONSUMED, SignalStatus.PENDING)
            }

            test("end-to-end update round trip on real Postgres: yield, send, wake, reply, poll") {
                val wf = WorkflowId("upd-pg-e2e-${UUID.randomUUID()}")

                suspend fun runApproval(): String = Suspendo.workflow(wf, journal) {
                    step("prepare") { """"prepared"""" }
                    val decision = awaitUpdate<String>("manager-approval")
                    replyUpdate("manager-approval", "noted:$decision")
                    "done:$decision"
                }

                val yielded = shouldThrowExactly<WorkflowYieldedException> { runApproval() }
                yielded.reason.shouldBeInstanceOf<YieldReason.Signal>().wait shouldBe
                    SignalWaitRef(wf, "manager-approval")

                val sent = Suspendo.sendUpdate(journal, wf, "manager-approval", "approved", idempotencyKey = "req-1")
                    .shouldBeInstanceOf<SendUpdateResult.Accepted>()

                // The producer's poll before consumption expires: null only at its own bound
                sent.handle.reply<String>(Duration.ofMillis(50), pollInterval = Duration.ofMillis(10)).shouldBeNull()

                val poller = SignalPoller(journal, scanInterval = Duration.ofSeconds(1)) { wait ->
                    if (wait.ref.workflowId == wf) runApproval()
                }
                poller.pollOnce().map { it.ref } shouldContain SignalWaitRef(wf, "manager-approval")
                journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()
                    .record.repliedAt.shouldNotBeNull()

                // Replay determinism: the re-invoked run returns the same reply-bearing verdict
                runApproval() shouldBe "done:approved"
                journal.recordUpdateReply(wf, "manager-approval", "\"drift\"") shouldBe
                    UpdateReplyStatus.ALREADY_REPLIED

                // The producer polls the journaled reply (DBOS get_event pattern)
                sent.handle.reply<String>(Duration.ofSeconds(5), pollInterval = Duration.ofMillis(20)) shouldBe
                    "noted:approved"
            }
        }
    }
}
