package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Which journal executes (issue #205): the journal passed to `PostgresWorker`
 * is the journal that runs. A [PostgresJournal] subclass is honoured verbatim
 * — its overrides execute in the worker's claim, heartbeat-renewal, and replay
 * paths — and a subclass whose `leaseDuration` conflicts with
 * [LeasePolicy.leaseDuration] fails fast at construction instead of being
 * silently rebuilt into a plain journal that drops the overrides. A plain
 * (non-subclass) journal keeps the rebuild. Zero real sleeps — the worker's
 * injectable `awaitInterval` gates every tick on a channel, the same seam the
 * heartbeat spec uses.
 */
class PostgresWorkerJournalSpec : FunSpec({

    if (TestPostgres.available) {
        beforeTest { TestPostgres.truncate() }
        afterSpec { TestPostgres.truncate() }

        fun wfId(prefix: String): WorkflowId = WorkflowId("$prefix-${UUID.randomUUID()}")
        fun journal(id: String, lease: Duration = JOURNAL_LEASE): PostgresJournal =
            PostgresJournal(TestPostgres.dataSource, WorkerId(id), lease)

        // LongParameterList: the helper mirrors the worker's own constructor
        // shape — journal, policy lease, the tick gate, and the workflow body.
        @Suppress("LongParameterList")
        fun tickGatedWorker(
            journal: PostgresJournal,
            policyLease: Duration,
            gate: JournalTickGate,
            body: suspend WorkflowContext.() -> Unit,
        ) = PostgresWorker(
            journal = journal,
            policy = LeasePolicy(leaseDuration = policyLease, heartbeatInterval = HEARTBEAT, adoptionInterval = POLL),
            awaitInterval = gate.awaitInterval,
            workflow = body,
        )

        test("a subclassed journal with a conflicting policy leaseDuration fails fast at construction") {
            val sub = CountingRenewalJournal(TestPostgres.dataSource, WorkerId("worker-sub"), JOURNAL_LEASE)

            val error = shouldThrow<IllegalArgumentException> {
                PostgresWorker(
                    journal = sub,
                    policy = LeasePolicy(leaseDuration = POLICY_LEASE),
                    workflow = {},
                )
            }
            error.message shouldBe
                "journal is a PostgresJournal subclass with leaseDuration $JOURNAL_LEASE; " +
                "PostgresWorker(policy.leaseDuration=$POLICY_LEASE) would silently rebuild it — " +
                "pass the policy's duration to the journal or drop the subclass"
        }

        test("a subclassed journal is executed as-is: the heartbeat renewal runs the subclass override") {
            val id = wfId("wf-journal-subclass")
            val ref = StepRef(id, "long-step")
            journal("dead-worker").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)

            val sub = CountingRenewalJournal(TestPostgres.dataSource, WorkerId("worker-b"), JOURNAL_LEASE)
            val started = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val gate = JournalTickGate()
            val errors = Channel<Pair<WorkflowId, Throwable>>(Channel.UNLIMITED)

            // Matching durations (30s journal, 30s policy): the worker must
            // execute the subclass itself, not a rebuilt plain journal.
            val worker = tickGatedWorker(sub, JOURNAL_LEASE, gate) {
                step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
            }
            val loop = launchWorker { worker.run { wf, cause -> errors.trySend(wf to cause) } }

            started.await()
            gate.requested.receive() shouldBe HEARTBEAT // heartbeat tick 1 is due
            gate.tick.send(Unit) // the renewal must run through the subclass override

            withTimeout(20.seconds) { sub.firstRenewal.await() }
            sub.renewals.get() shouldBe 1

            allowFinish.complete(Unit) // the body still runs to completion
            gate.parked.await() // the loop went idle: the adoption fully finished
            loop.cancelAndJoin()

            TestPostgres.storedWorkflow(id).status shouldBe "COMPLETED"
            errors.tryReceive().getOrNull().shouldBeNull() // no error surfaced
        }

        test("a plain journal with a differing policy leaseDuration keeps the rebuild") {
            val id = wfId("wf-journal-plain")
            val ref = StepRef(id, "long-step")
            journal("dead-worker").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)

            // A plain (non-subclass) journal with its own 10s duration and a
            // 60s policy: constructing must not throw, and the engine's
            // markRunning during the replay must write the lease with the
            // rebuilt journal's policy duration (60s), not the journal's own
            // 10s — the rebuild stays for non-subclass users.
            val plain = journal("worker-b", lease = 10.seconds)
            val started = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val gate = JournalTickGate()

            val worker = tickGatedWorker(plain, POLICY_LEASE, gate) {
                step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
            }
            val loop = launchWorker { worker.run() }

            started.await()
            (TestPostgres.leaseRemainingSeconds(ref)!! > 45.0) shouldBe true // rebuilt → the policy's 60s

            allowFinish.complete(Unit)
            gate.parked.await()
            loop.cancelAndJoin()

            TestPostgres.storedWorkflow(id).status shouldBe "COMPLETED"
        }
    }
})

/** Gates every worker tick on a channel pair (the heartbeat spec's seam). */
private class JournalTickGate {
    val requested = Channel<Duration>(Channel.UNLIMITED)
    val tick = Channel<Unit>()
    val parked = CompletableDeferred<Unit>()

    val awaitInterval: suspend (Duration) -> Unit = { d ->
        if (d == HEARTBEAT) {
            requested.send(d)
            tick.receive()
        } else {
            parked.complete(Unit)
            CompletableDeferred<Unit>().await()
        }
    }
}

/**
 * A `PostgresJournal` whose `renewWorkflowLease` counts every invocation and
 * completes [firstRenewal] on the first one — the observable proof that the
 * worker executed the subclass and not a rebuilt plain journal.
 */
private class CountingRenewalJournal(
    dataSource: DataSource,
    workerId: WorkerId,
    leaseDuration: Duration,
) : PostgresJournal(dataSource, workerId, leaseDuration) {

    val renewals = AtomicInteger()
    val firstRenewal = CompletableDeferred<Unit>()

    override suspend fun renewWorkflowLease(
        workflowId: WorkflowId,
        claimant: WorkerId,
        duration: Duration,
    ): Boolean {
        renewals.incrementAndGet()
        firstRenewal.complete(Unit)
        return super.renewWorkflowLease(workflowId, claimant, duration)
    }
}

/**
 * A background worker loop, on an injected dispatcher (issue #215) with a
 * multithreaded default: the loop's journal calls block on JDBC (the journal
 * hops to Dispatchers.IO internally) while the test body synchronizes over
 * channels in real time, so the loop must never share the body's dispatcher.
 */
private fun CoroutineScope.launchWorker(
    io: CoroutineDispatcher = Dispatchers.IO,
    block: suspend CoroutineScope.() -> Unit,
) = launch(io, block = block)

private val JOURNAL_LEASE: Duration = 30.seconds
private val POLICY_LEASE: Duration = 60.seconds
private val HEARTBEAT: Duration = 10.seconds
private val POLL: Duration = 1.seconds
