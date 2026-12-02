package dev.suspendo.postgres

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.WorkflowYieldedException
import dev.suspendo.core.YieldReason
import dev.suspendo.test.AbstractSignalJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * Shared [AbstractSignalJournalContract] (D13/D17) against real Postgres (Testcontainers)
 * plus Postgres-specific invariants: `jsonb` payload normalization, concurrent
 * `FOR UPDATE SKIP LOCKED` consumption race, D4/D5 DB-clock gate on signal deadlines,
 * end-to-end [SignalPoller] wakeup on real Postgres, and corrupt-status mapping guards.
 */
class PostgresJournalSignalContractSpec : AbstractSignalJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    markTerminal = { journal, workflowId, completed ->
        val pg = journal as PostgresJournal
        if (completed) pg.markWorkflowCompleted(workflowId) else pg.markWorkflowFailed(workflowId)
    },
) {
    init {
        test("SignalRowCodec rejects unknown signal and wait statuses loudly") {
            shouldThrow<IllegalStateException> { SignalRowCodec.parseSignalStatus("BOGUS") }
            shouldThrow<IllegalStateException> { SignalRowCodec.parseWaitStatus("BOGUS") }
        }

        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("signal payload is stored as jsonb and normalized by Postgres") {
                val wf = WorkflowId("sig-pg-jsonb-${UUID.randomUUID()}")
                val ref = SignalWaitRef(wf, "approval")
                journal.sendSignal(wf, "approval", """{"reviewer":"alice","approved":true}""")
                val resolved = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = Instant.EPOCH)
                resolved.status shouldBe SignalWaitStatus.RESOLVED
                resolved.resolvedPayload shouldBe """{"approved": true, "reviewer": "alice"}"""
            }

            test("concurrent replays on the same signal wait consume exactly one signal and share the payload") {
                val wf = WorkflowId("sig-pg-race-${UUID.randomUUID()}")
                val ref = SignalWaitRef(wf, "approval")
                journal.sendSignal(wf, "approval", """{"seq":1}""")
                journal.sendSignal(wf, "approval", """{"seq":2}""")

                val gate = CompletableDeferred<Unit>()
                val workers = List(4) { PostgresJournal(TestPostgres.dataSource) }
                val results = coroutineScope {
                    val calls = workers.map { worker ->
                        async {
                            gate.await()
                            worker.resolveOrRegisterWait(ref, "approval", deadline = null, now = Instant.EPOCH)
                        }
                    }
                    gate.complete(Unit)
                    calls.awaitAll()
                }

                results.all { it.status == SignalWaitStatus.RESOLVED } shouldBe true
                results.map { it.resolvedPayload }.toSet() shouldBe setOf("""{"seq": 1}""")
                journal.listSignals(wf, "approval").map { it.status } shouldBe
                    listOf(SignalStatus.CONSUMED, SignalStatus.PENDING)
            }

            test("DB-clock gate: a host clock ahead of Postgres now() cannot wake or time out a future wait early") {
                val wf = WorkflowId("sig-pg-clock-${UUID.randomUUID()}")
                val ref = SignalWaitRef(wf, "approval")
                val futureDeadline = Instant.now().plusSeconds(3600)
                journal.resolveOrRegisterWait(ref, "approval", deadline = futureDeadline, now = Instant.now())
                TestPostgres.shiftSignalWaitDeadline(ref, 3600)

                val farAhead = Instant.now().plusSeconds(86_400 * 365)
                journal.pollDueSignalWaits(farAhead).map { it.ref } shouldNotContain ref
                journal.resolveOrRegisterWait(ref, "approval", deadline = futureDeadline, now = farAhead).status shouldBe
                    SignalWaitStatus.WAITING

                // Once Postgres now() passes the deadline, poll and resolution both open the gate
                TestPostgres.shiftSignalWaitDeadline(ref, -1)
                journal.pollDueSignalWaits(Instant.now()).map { it.ref } shouldContain ref
                journal.resolveOrRegisterWait(ref, "approval", deadline = futureDeadline, now = Instant.now()).status shouldBe
                    SignalWaitStatus.TIMED_OUT
            }

            test("end-to-end SignalPoller wakeup resumes a yielded workflow on real Postgres") {
                val wf = WorkflowId("sig-pg-e2e-${UUID.randomUUID()}")
                var resumedResult: String? = null
                var beforeRuns = 0

                suspend fun runWorkflow(): String = Suspendo.workflow(wf, journal) {
                    val prefix = step("prepare") { beforeRuns++; """"ok"""" }
                    val approved = awaitSignal<String>("manager-approval")
                    "$prefix:$approved"
                }

                val yielded = shouldThrowExactly<WorkflowYieldedException> { runWorkflow() }
                yielded.reason.shouldBeInstanceOf<YieldReason.Signal>().wait shouldBe
                    SignalWaitRef(wf, "manager-approval")
                yielded.timer shouldBe null

                Suspendo.sendSignal(journal, wf, "manager-approval", "yes", idempotencyKey = "req-pg-1")
                    .shouldBeInstanceOf<SendSignalResult.Accepted>()

                val poller = SignalPoller(journal, scanInterval = Duration.ofSeconds(1)) { wait ->
                    if (wait.ref.workflowId == wf) {
                        resumedResult = runWorkflow()
                    }
                }
                poller.pollOnce().map { it.ref } shouldContain SignalWaitRef(wf, "manager-approval")
                resumedResult shouldBe """"ok":yes"""
                beforeRuns shouldBe 1
                poller.pollOnce().map { it.ref } shouldNotContain SignalWaitRef(wf, "manager-approval")
            }
        }
    }
}
