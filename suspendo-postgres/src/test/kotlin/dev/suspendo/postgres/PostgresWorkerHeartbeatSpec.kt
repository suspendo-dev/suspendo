package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import javax.sql.DataSource
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Heartbeat resilience (issue #179): one failed lease renewal must not abort a
 * healthy in-flight run. Zero real sleeps — the worker's injectable
 * `awaitInterval` gates every heartbeat tick on a channel, and a
 * [PostgresJournal] subclass throws from `renewWorkflowLease` on exactly the
 * ticks a test releases.
 */
class PostgresWorkerHeartbeatSpec : FunSpec({

    if (TestPostgres.available) {
        beforeTest { TestPostgres.truncate() }
        afterSpec { TestPostgres.truncate() }

        fun wfId(prefix: String): WorkflowId = WorkflowId("$prefix-${UUID.randomUUID()}")
        fun journal(id: String): PostgresJournal = PostgresJournal(TestPostgres.dataSource, WorkerId(id), LEASE)

        fun tickGatedWorker(journal: PostgresJournal, gate: TickGate, body: suspend WorkflowContext.() -> Unit) =
            PostgresWorker(
                journal = journal,
                policy = LeasePolicy(leaseDuration = LEASE, heartbeatInterval = HEARTBEAT, adoptionInterval = POLL),
                awaitInterval = gate.awaitInterval,
                workflow = body,
            )

        test("one failed renewal does not abort the run: onError once, heartbeat keeps ticking, lease renewed")
            .config(timeout = 90.seconds) {
                val id = wfId("wf-heartbeat-blip")
                val ref = StepRef(id, "long-step")
                journal("dead-worker").markRunning(ref)
                TestPostgres.shiftLease(ref, -1)

                val flaky = FlakyRenewalJournal(TestPostgres.dataSource, WorkerId("worker-b"), LEASE, failuresLeft = 1)
                val started = CompletableDeferred<Unit>()
                val allowFinish = CompletableDeferred<Unit>()
                val gate = TickGate()
                val renewalErrors = Channel<Pair<WorkflowId, Throwable>>(Channel.UNLIMITED)

                val worker = tickGatedWorker(flaky, gate) {
                    step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
                }
                val loop = launchWorker { worker.run { wf, cause -> renewalErrors.trySend(wf to cause) } }

                started.await()
                gate.requested.receive() shouldBe HEARTBEAT // heartbeat tick 1 is due
                gate.tick.send(Unit) // renewal fails — the decorator throws once

                renewalErrors.receive().let { (failed, cause) ->
                    failed shouldBe id
                    cause.message shouldBe "renewal blip"
                }

                withTimeout(20.seconds) { gate.requested.receive() } shouldBe HEARTBEAT // the heartbeat survived
                TestPostgres.shiftLease(ref, 5) // short lease: the next renewal must visibly extend it
                gate.tick.send(Unit) // renewal succeeds
                flaky.firstSuccessfulRenewal.await()
                (TestPostgres.leaseRemainingSeconds(ref)!! > 20.0) shouldBe true

                allowFinish.complete(Unit) // the body still runs to completion
                gate.parked.await() // the loop went idle: the adoption fully finished
                loop.cancelAndJoin()

                TestPostgres.storedRow(ref).status shouldBe "COMPLETED"
                TestPostgres.storedWorkflow(id).status shouldBe "COMPLETED"
                flaky.renewals.get() shouldBe 2 // one failed tick + one renewed tick
                renewalErrors.tryReceive().getOrNull().shouldBeNull() // onError fired exactly once
            }

        test("renewals failing on every tick: the body still completes and onError fires for each tick")
            .config(timeout = 90.seconds) {
                val id = wfId("wf-heartbeat-dead")
                val ref = StepRef(id, "long-step")
                journal("dead-worker").markRunning(ref)
                TestPostgres.shiftLease(ref, -1)

                val flaky = FlakyRenewalJournal(TestPostgres.dataSource, WorkerId("worker-b"), LEASE, failuresLeft = Int.MAX_VALUE)
                val started = CompletableDeferred<Unit>()
                val allowFinish = CompletableDeferred<Unit>()
                val gate = TickGate()
                val renewalErrors = Channel<Pair<WorkflowId, Throwable>>(Channel.UNLIMITED)

                val worker = tickGatedWorker(flaky, gate) {
                    step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
                }
                val loop = launchWorker { worker.run { wf, cause -> renewalErrors.trySend(wf to cause) } }

                started.await()
                repeat(3) {
                    gate.requested.receive() shouldBe HEARTBEAT
                    gate.tick.send(Unit) // every renewal fails
                    renewalErrors.receive().let { (failed, cause) ->
                        failed shouldBe id
                        cause.message shouldBe "renewal blip"
                    }
                }

                allowFinish.complete(Unit) // the body still runs to completion
                gate.parked.await() // the loop went idle: the adoption fully finished
                loop.cancelAndJoin()

                TestPostgres.storedRow(ref).status shouldBe "COMPLETED"
                TestPostgres.storedWorkflow(id).status shouldBe "COMPLETED"
                flaky.renewals.get() shouldBe 3 // one onError per failed tick
                flaky.renewed.get() shouldBe 0
                renewalErrors.tryReceive().getOrNull().shouldBeNull() // exactly three, no more
            }

        test("cancellation stops the heartbeat immediately; the run stays leased for adoption")
            .config(timeout = 90.seconds) {
                val id = wfId("wf-heartbeat-cancel")
                val ref = StepRef(id, "long-step")
                journal("dead-worker").markRunning(ref)
                TestPostgres.shiftLease(ref, -1)

                val flaky = FlakyRenewalJournal(TestPostgres.dataSource, WorkerId("worker-b"), LEASE, failuresLeft = 0)
                val started = CompletableDeferred<Unit>()
                val allowFinish = CompletableDeferred<Unit>()
                val gate = TickGate()
                val renewalErrors = Channel<Pair<WorkflowId, Throwable>>(Channel.UNLIMITED)

                val worker = tickGatedWorker(flaky, gate) {
                    step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
                }
                val loop = launchWorker { worker.run { wf, cause -> renewalErrors.trySend(wf to cause) } }

                started.await()
                gate.requested.receive() shouldBe HEARTBEAT // a tick is due; the heartbeat is parked on it
                withTimeout(20.seconds) { loop.cancelAndJoin() } // stops without the released tick

                flaky.renewals.get() shouldBe 0 // the parked tick never fired, nothing fired after
                renewalErrors.tryReceive().getOrNull().shouldBeNull()
                TestPostgres.storedRow(ref).apply { status shouldBe "RUNNING"; leasedBy shouldBe "worker-b" }
            }

        test("a CancellationException from the renewal is cancellation, not a blip: the heartbeat stops quietly")
            .config(timeout = 90.seconds) {
                val id = wfId("wf-heartbeat-ce")
                val ref = StepRef(id, "long-step")
                journal("dead-worker").markRunning(ref)
                TestPostgres.shiftLease(ref, -1)

                val started = CompletableDeferred<Unit>()
                val allowFinish = CompletableDeferred<Unit>()
                val gate = TickGate()
                val renewalErrors = Channel<Pair<WorkflowId, Throwable>>(Channel.UNLIMITED)

                val worker = tickGatedWorker(
                    CancellingRenewalJournal(TestPostgres.dataSource, WorkerId("worker-b"), LEASE),
                    gate,
                ) {
                    step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
                }
                val loop = launchWorker { worker.run { wf, cause -> renewalErrors.trySend(wf to cause) } }

                started.await()
                gate.requested.receive() shouldBe HEARTBEAT // the first tick is due; the heartbeat parks on it
                gate.tick.send(Unit) // the renewal throws CancellationException

                // Cancellation still stops the heartbeat immediately (issue #179): the renewal's
                // cancellation is neither a reportable blip (no onError) nor a reason to keep
                // ticking — the heartbeat ends cancelled and no second tick is ever requested.
                try {
                    withTimeout(2.seconds) { gate.requested.receive() }
                    error("the heartbeat requested another tick after its renewal was cancelled")
                } catch (expected: TimeoutCancellationException) {
                    // the heartbeat is gone, as the contract demands
                }
                renewalErrors.tryReceive().getOrNull().shouldBeNull() // the CE never reached onError

                allowFinish.complete(Unit) // the body still runs to its verdict
                withTimeout(20.seconds) {
                    while (TestPostgres.storedWorkflow(id).status != "COMPLETED") delay(10)
                }
                loop.cancelAndJoin()
            }
    }
})

/**
 * A `PostgresJournal` whose `renewWorkflowLease` always throws
 * [kotlinx.coroutines.CancellationException] — the renewal interrupted by the
 * run's cancellation (the heartbeat's CancellationException rethrow arm).
 */
private class CancellingRenewalJournal(
    dataSource: DataSource,
    workerId: WorkerId,
    leaseDuration: Duration,
) : PostgresJournal(dataSource, workerId, leaseDuration) {

    override suspend fun renewWorkflowLease(
        workflowId: WorkflowId,
        claimant: WorkerId,
        duration: Duration,
    ): Boolean = throw CancellationException("renewal cancelled")
}

/**
 * Gates every worker tick on a channel pair: a heartbeat pause announces
 * itself on [requested] and blocks on [tick] until the test releases the
 * renewal; an idle poll pause only fires [parked] (the adoption loop reaches
 * it after `claimNext` returned null — i.e. the previous adoption fully
 * finished) and then blocks until cancellation.
 */
private class TickGate {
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
 * A `PostgresJournal` whose `renewWorkflowLease` throws on the first
 * [failuresLeft] renewals and delegates afterwards — the transient-renewal
 * blip of issue #179, plus the renewal counters the assertions read.
 */
private class FlakyRenewalJournal(
    dataSource: DataSource,
    workerId: WorkerId,
    leaseDuration: Duration,
    private var failuresLeft: Int,
) : PostgresJournal(dataSource, workerId, leaseDuration) {

    val renewals = AtomicInteger()
    val renewed = AtomicInteger()
    val firstSuccessfulRenewal = CompletableDeferred<Unit>()

    override suspend fun renewWorkflowLease(
        workflowId: WorkflowId,
        claimant: WorkerId,
        duration: Duration,
    ): Boolean {
        renewals.incrementAndGet()
        if (failuresLeft > 0) {
            failuresLeft--
            error("renewal blip")
        }
        val extended = super.renewWorkflowLease(workflowId, claimant, duration)
        if (extended) {
            renewed.incrementAndGet()
            firstSuccessfulRenewal.complete(Unit)
        }
        return extended
    }
}

/**
 * A background worker loop, on an injected dispatcher (issue #215) with a
 * multithreaded default: the loop's journal calls block on JDBC (the journal
 * hops to Dispatchers.IO internally) and its heartbeat ticks are real-time
 * gated, so the loop must never share the test body's dispatcher.
 */
private fun CoroutineScope.launchWorker(
    io: CoroutineDispatcher = Dispatchers.IO,
    block: suspend CoroutineScope.() -> Unit,
) = launch(io, block = block)

private val LEASE: Duration = 30.seconds
private val HEARTBEAT: Duration = 10.seconds
private val POLL: Duration = 1.seconds
