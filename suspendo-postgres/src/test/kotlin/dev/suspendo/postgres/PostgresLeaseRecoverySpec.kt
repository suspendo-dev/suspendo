package dev.suspendo.postgres

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Lease-based recovery integration tests against real Postgres 18 (issue #6, D5).
 * Zero real sleeps: lease expiry/near-expiry uses Postgres DB time (`shiftLease`),
 * and worker ticks use [PostgresWorker]'s injectable `awaitInterval`.
 */
class PostgresLeaseRecoverySpec : FunSpec({

    if (TestPostgres.available) {
        beforeTest { TestPostgres.truncate() }
        afterSpec { TestPostgres.truncate() }

        fun wfId(prefix: String): WorkflowId = WorkflowId("$prefix-${UUID.randomUUID()}")
        fun journal(id: String): PostgresJournal = PostgresJournal(TestPostgres.dataSource, WorkerId(id), LEASE)

        test("crash recovery: worker A dies mid-step, worker B adopts after expiry; completed steps skip") {
            val id = wfId("wf-crash")
            val runs = mapOf("charge" to AtomicInteger(), "notify" to AtomicInteger(), "finalize" to AtomicInteger())
            val enteredNotify = CompletableDeferred<Unit>()
            val freeze = CompletableDeferred<Unit>()

            suspend fun WorkflowContext.orderFlow(crashInNotify: Boolean) {
                step("charge") { runs.getValue("charge").incrementAndGet(); """{"charged": true}""" }
                step("notify") {
                    runs.getValue("notify").incrementAndGet()
                    if (crashInNotify) {
                        enteredNotify.complete(Unit)
                        freeze.await()
                    }
                    """{"notified": true}"""
                }
                step("finalize") { runs.getValue("finalize").incrementAndGet(); """{"done": true}""" }
            }

            val workerA = launch(Dispatchers.IO) { Suspendo.workflow(id, journal("worker-a")) { orderFlow(true) } }
            enteredNotify.await()
            workerA.cancelAndJoin()

            val notifyRef = StepRef(id, "notify")
            TestPostgres.storedRow(StepRef(id, "charge")).leasedBy.shouldBeNull()
            TestPostgres.storedRow(notifyRef).apply { status shouldBe "RUNNING"; leasedBy shouldBe "worker-a" }

            val workerB = PostgresWorker(journal("worker-b")) { orderFlow(false) }
            workerB.adoptOnce().shouldBeNull() // live lease cannot be stolen

            TestPostgres.shiftLease(notifyRef, -1)
            val claimed = workerB.adoptOnce().shouldNotBeNull()
            claimed.ref shouldBe notifyRef
            claimed.leasedBy shouldBe WorkerId("worker-b")

            runs.getValue("charge").get() shouldBe 1
            runs.getValue("notify").get() shouldBe 2
            runs.getValue("finalize").get() shouldBe 1
            TestPostgres.storedRow(notifyRef).apply {
                status shouldBe "COMPLETED"
                attempt shouldBe 2
                leasedBy.shouldBeNull()
                leaseUntil.shouldBeNull()
            }
            workerB.adoptOnce().shouldBeNull()
        }

        test("adopted FAILED step re-executes and supersedes the recorded failure") {
            val ref = StepRef(wfId("wf-failed"), "charge")
            journal("worker-a").fail(ref, StepOutcome.Failed("gateway down", retryable = false))
            val workerB = PostgresWorker(journal("worker-b")) { step("charge") { """{"recovered": true}""" } }

            workerB.adoptOnce().shouldNotBeNull().ref shouldBe ref
            TestPostgres.storedRow(ref).apply {
                status shouldBe "COMPLETED"
                attempt shouldBe 2
                errorMessage.shouldBeNull()
                leasedBy.shouldBeNull()
                leaseUntil.shouldBeNull()
            }
        }

        test("concurrency: N workers race to adopt one expired step — exactly one claims and executes it") {
            val ref = StepRef(wfId("wf-race-one"), "charge")
            journal("dead-worker").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)

            val executions = AtomicInteger()
            val inFlight = AtomicInteger()
            val maxInFlight = AtomicInteger()

            val claims = raceWorkers(CONCURRENT_WORKERS) { idx ->
                PostgresWorker(journal("worker-$idx")) {
                    step("charge") {
                        val active = inFlight.incrementAndGet()
                        maxInFlight.accumulateAndGet(active, ::maxOf)
                        executions.incrementAndGet()
                        yield()
                        inFlight.decrementAndGet()
                        """{"worker": $idx}"""
                    }
                }.adoptOnce()
            }

            claims.filterNotNull() shouldHaveSize 1
            executions.get() shouldBe 1
            maxInFlight.get() shouldBe 1
            TestPostgres.storedRow(ref).status shouldBe "COMPLETED"
        }

        test("concurrency: N workers claim M expired runs via SKIP LOCKED — distinct winners, no duplicates") {
            val dead = journal("dead-worker")
            val abandoned = (1..ABANDONED_RUNS).map { idx ->
                wfId("wf-batch-$idx").also { id ->
                    val ref = StepRef(id, "charge")
                    dead.markRunning(ref)
                    TestPostgres.shiftLease(ref, -1)
                }
            }.toSet()

            val winners = raceWorkers(CONCURRENT_WORKERS) { idx -> journal("worker-$idx").claimNext() }.filterNotNull()

            winners shouldHaveSize ABANDONED_RUNS
            winners.map { it.workflowId }.toSet() shouldBe abandoned
            winners.forEach { claimed ->
                TestPostgres.storedRow(claimed.ref).leasedBy shouldBe claimed.leasedBy.value
                (TestPostgres.leaseRemainingSeconds(claimed.ref)!! > 20.0) shouldBe true
            }
        }

        test("lease renewal: heartbeat extends lease while a step executes and blocks competing claims") {
            val ref = StepRef(wfId("wf-renew"), "long-step")
            journal("dead-worker").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)

            val started = CompletableDeferred<Unit>()
            val allowFinish = CompletableDeferred<Unit>()
            val requested = Channel<Duration>(Channel.UNLIMITED)
            val tick = Channel<Unit>()

            val workerB = PostgresWorker(
                journal = journal("worker-b"),
                policy = LeasePolicy(leaseDuration = LEASE, heartbeatInterval = HEARTBEAT),
                awaitInterval = { d -> requested.send(d); tick.receive() },
            ) {
                step("long-step") { started.complete(Unit); allowFinish.await(); """{"done": true}""" }
            }

            val adoption = async(Dispatchers.IO) { workerB.adoptOnce() }
            started.await()
            requested.receive() shouldBe HEARTBEAT

            TestPostgres.shiftLease(ref, 5)
            (TestPostgres.leaseRemainingSeconds(ref)!! < 10.0) shouldBe true
            tick.send(Unit)
            requested.receive() shouldBe HEARTBEAT

            (TestPostgres.leaseRemainingSeconds(ref)!! > 20.0) shouldBe true
            journal("worker-c").claimNext().shouldBeNull()

            allowFinish.complete(Unit)
            adoption.await().shouldNotBeNull()
            TestPostgres.storedRow(ref).apply { status shouldBe "COMPLETED"; leasedBy.shouldBeNull() }
            TestPostgres.leaseRemainingSeconds(ref).shouldBeNull()
        }

        test("renewLease rejects non-owners, expired leases, and completed steps") {
            val ref = StepRef(wfId("wf-guards"), "charge")
            val workerA = journal("worker-a")
            workerA.markRunning(ref)
            journal("worker-b").renewLease(ref) shouldBe false
            workerA.renewLease(ref) shouldBe true
            TestPostgres.shiftLease(ref, -1)
            workerA.renewLease(ref) shouldBe false
            workerA.complete(ref, StepOutcome.Completed("""{"ok": true}"""))
            workerA.renewLease(ref) shouldBe false
        }

        test("adoption loop idles on empty queue, survives failures, and adopts once a lease expires") {
            val id = wfId("wf-loop")
            val ref = StepRef(id, "charge")
            val polled = Channel<Duration>(Channel.UNLIMITED)
            val trigger = Channel<Unit>()
            val shouldFail = AtomicBoolean(true)
            val errors = CopyOnWriteArrayList<Pair<WorkflowId, String?>>()

            val workerB = PostgresWorker(
                journal = journal("worker-b"),
                policy = LeasePolicy(leaseDuration = LEASE, heartbeatInterval = HEARTBEAT, adoptionInterval = POLL),
                awaitInterval = { d ->
                    if (d == POLL) {
                        polled.send(d)
                        trigger.receive()
                    } else {
                        CompletableDeferred<Unit>().await()
                    }
                },
            ) {
                step("charge") { check(!shouldFail.get()) { "transient" }; """{"ok": true}""" }
            }

            val loop = launch(Dispatchers.IO) { workerB.run { wf, cause -> errors += wf to cause.message } }
            polled.receive() shouldBe POLL

            journal("worker-a").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)
            trigger.send(Unit)
            polled.receive() shouldBe POLL
            errors shouldBe listOf(id to "transient")

            shouldFail.set(false)
            trigger.send(Unit)
            polled.receive() shouldBe POLL
            loop.cancelAndJoin()
            TestPostgres.storedRow(ref).status shouldBe "COMPLETED"
        }
    }
})

private suspend fun <T> raceWorkers(count: Int, action: suspend (Int) -> T): List<T> = coroutineScope {
    val gate = CompletableDeferred<Unit>()
    val ready = List(count) { CompletableDeferred<Unit>() }
    val workers = (1..count).map { idx ->
        async(Dispatchers.IO, start = CoroutineStart.LAZY) {
            ready[idx - 1].complete(Unit)
            gate.await()
            action(idx)
        }
    }
    workers.forEach { it.start() }
    ready.forEach { it.await() }
    gate.complete(Unit)
    workers.map { it.await() }
}

private const val CONCURRENT_WORKERS = 8
private const val ABANDONED_RUNS = 4
private val LEASE: Duration = 30.seconds
private val HEARTBEAT: Duration = 10.seconds
private val POLL: Duration = 1.seconds
