package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.time.Duration as JavaDuration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Yielded adoptions are sleeping runs, not failed ones (issue #180): a replay
 * that ends in a durable wait (`delayUntil` / `awaitSignal`) unwinds with
 * [dev.suspendo.core.WorkflowYieldedException], and the worker must treat it
 * the way the queue and schedule pollers already do at their invocation
 * boundaries — no error report, no idle pause. Zero real sleeps: lease expiry
 * uses Postgres DB time (`shiftLease`), the timer wake-up uses the journal's
 * `markTimerFired`, and worker ticks use [PostgresWorker]'s injectable
 * `awaitInterval`.
 */
class PostgresWorkerYieldSpec : FunSpec({

    if (TestPostgres.available) {
        beforeTest { TestPostgres.truncate() }
        afterSpec { TestPostgres.truncate() }

        fun wfId(prefix: String): WorkflowId = WorkflowId("$prefix-${UUID.randomUUID()}")
        fun journal(id: String): PostgresJournal = PostgresJournal(TestPostgres.dataSource, WorkerId(id), LEASE)

        suspend fun claimable(id: WorkflowId): StepRef {
            val ref = StepRef(id, "charge")
            journal("dead-worker").markRunning(ref)
            TestPostgres.shiftLease(ref, -1)
            return ref
        }

        test("a yielding adoption is not an error: onError never fires and no adoption pause is taken")
            .config(timeout = 90.seconds) {
                val idA = wfId("wf-yield-a")
                val idB = wfId("wf-yield-b")
                val refA = claimable(idA)
                val refB = claimable(idB)

                val executions = AtomicInteger()
                val polled = Channel<Duration>(Channel.UNLIMITED)
                val trigger = Channel<Unit>()
                val errors = CopyOnWriteArrayList<Pair<WorkflowId, String?>>()

                val worker = PostgresWorker(
                    journal = journal("worker-b"),
                    policy = LeasePolicy(leaseDuration = LEASE, heartbeatInterval = HEARTBEAT, adoptionInterval = POLL),
                    awaitInterval = { d ->
                        if (d == POLL) {
                            polled.send(d)
                            trigger.receive()
                        } else {
                            CompletableDeferred<Unit>().await() // a heartbeat tick; cancelled with the adoption
                        }
                    },
                ) {
                    delayUntil("pause", JavaDuration.ofHours(1))
                    step("charge") { executions.incrementAndGet(); """{"ok": true}""" }
                }

                val loop = launchWorker { worker.run { wf, cause -> errors += wf to cause.message } }

                // The loop's first idle pause must come only after BOTH orphaned
                // runs were adopted and yielded: a pause arriving with one run
                // still claimable would mean the first yield was misread as an
                // error and charged the adoptionInterval.
                polled.receive() shouldBe POLL
                TestPostgres.timerRowCount(TimerRef(idA, "pause")) shouldBe 1 // yielded: wait journaled
                TestPostgres.timerRowCount(TimerRef(idB, "pause")) shouldBe 1 // adopted too — no pause in between
                errors shouldHaveSize 0

                // The wake-up (the TimerPoller's job, simulated): the timers
                // fire, the claimed rows' leases expire, and the second
                // invocations resume past the waits and complete.
                journal("worker-b").markTimerFired(TimerRef(idA, "pause"))
                journal("worker-b").markTimerFired(TimerRef(idB, "pause"))
                TestPostgres.shiftLease(refA, -1)
                TestPostgres.shiftLease(refB, -1)
                trigger.send(Unit)
                polled.receive() shouldBe POLL

                executions.get() shouldBe 2 // each run resumed exactly once past its wait
                errors shouldHaveSize 0
                loop.cancelAndJoin()
                TestPostgres.storedRow(refA).status shouldBe "COMPLETED"
                TestPostgres.storedRow(refB).status shouldBe "COMPLETED"
                TestPostgres.storedWorkflow(idA).status shouldBe "COMPLETED"
                TestPostgres.storedWorkflow(idB).status shouldBe "COMPLETED"
            }

        test("adoptOnce returns the claimed run of a yielding replay, and completes it on the second adoption")
            .config(timeout = 90.seconds) {
                val id = wfId("wf-yield-once")
                val ref = claimable(id)

                val executions = AtomicInteger()
                val worker = PostgresWorker(journal("worker-b")) {
                    delayUntil("pause", JavaDuration.ofHours(1))
                    step("charge") { executions.incrementAndGet(); """{"ok": true}""" }
                }

                val first = worker.adoptOnce().shouldNotBeNull()
                first.ref shouldBe ref
                first.leasedBy shouldBe WorkerId("worker-b")
                executions.get() shouldBe 0 // yielded before the step ever ran
                TestPostgres.timerRowCount(TimerRef(id, "pause")) shouldBe 1
                TestPostgres.storedWorkflow(id).status shouldBe "RUNNING" // a yield writes no verdict

                journal("worker-b").markTimerFired(TimerRef(id, "pause")) // the TimerPoller's wake-up
                TestPostgres.shiftLease(ref, -1)
                worker.adoptOnce().shouldNotBeNull()

                executions.get() shouldBe 1 // resumed exactly once past the wait
                TestPostgres.storedRow(ref).status shouldBe "COMPLETED"
                TestPostgres.storedWorkflow(id).status shouldBe "COMPLETED"
                worker.adoptOnce().shouldBeNull() // terminal header — never re-claimed
            }

        test("adoptOnce rethrows a replay failure that is not a yield") {
            val id = wfId("wf-adopt-fail")
            val ref = claimable(id)

            val worker = PostgresWorker(journal("worker-b")) {
                step("charge") { error("worker exploded") }
            }

            val failure = shouldThrowExactly<IllegalStateException> { worker.adoptOnce() }
            failure.message shouldBe "worker exploded"
            TestPostgres.storedWorkflow(id).status shouldBe "RUNNING" // a failed replay writes no verdict
        }
    }
})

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

private val LEASE: Duration = 30.seconds
private val HEARTBEAT: Duration = 10.seconds
private val POLL: Duration = 1.seconds
