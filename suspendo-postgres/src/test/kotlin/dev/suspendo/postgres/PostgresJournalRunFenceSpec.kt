package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowFenceChangedException
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.test.AbstractRunFenceContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The run-fence contract ([AbstractRunFenceContract], issue #223) against
 * [PostgresJournal] on Testcontainers — the fences move through the **real**
 * admin writes ([AdminWriteOps.kill]/[AdminWriteOps.retry], their bumps in the
 * steps' own transaction) — plus storage-level probes: the aborted stale write
 * leaves the kill's marks (`FAILED`, `"killed by admin"`, non-retryable) and
 * the killed FAILED header intact at the table level, the monotone fence
 * advances 0 → 1 → 2 across kill and retry while engine writers never move it,
 * and the queue poller's fenced boundary leaves the killed verdict standing.
 *
 * The race seam is the delegating `Journal` from the shared contract (pure
 * coroutine handshakes — no sleeps, no timing races); lease expiries age in
 * database time ([TestPostgres.shiftLease], the D4/D5 clock contract).
 */
class PostgresJournalRunFenceSpec : AbstractRunFenceContract(
    newJournal = {
        if (TestPostgres.available) {
            PostgresJournal(TestPostgres.dataSource, WorkerId("fence-223-${UUID.randomUUID()}"), leaseDuration = 30.seconds)
        } else {
            null
        }
    },
    moveFence = { j, wf -> check((j as AdminWriteOps).kill(wf) == AdminWriteResult.ACCEPTED) { "the contract's kill must be accepted" } },
    reopenRun = { j, wf -> check((j as AdminWriteOps).retry(wf) == AdminWriteResult.ACCEPTED) { "the contract's retry must be accepted" } },
) {

    init {
        if (TestPostgres.available) {
            // Global count assertions (the queue boundary test scans items), so
            // every test starts from an empty journal.
            beforeEach { TestPostgres.truncateAll() }

            test("storage level: the fence column is additive, starts at 0, and only admin writes move it") {
                val j = journal()
                val wf = WorkflowId("fence-migration-${UUID.randomUUID()}")
                Suspendo.workflow(wf, j) {
                    step("a") { """{"a":1}""" }
                }

                // A plain engine run: header created at fence 0, engine writes
                // (markRunning, complete) never bump it.
                TestPostgres.storedWorkflow(wf).fence shouldBe 0

                // One bump per admin write — kill then retry: 0 → 1 → 2.
                j.kill(wf) shouldBe AdminWriteResult.ACCEPTED
                TestPostgres.storedWorkflow(wf).fence shouldBe 1
                j.retry(wf) shouldBe AdminWriteResult.ACCEPTED
                TestPostgres.storedWorkflow(wf).fence shouldBe 2
            }

            test("storage level: the stale write leaves the kill's marks and the killed header standing") {
                val j = journal()
                val wf = WorkflowId("fence-kill-${UUID.randomUUID()}")
                seedKilledRun(j, wf)
                var staleBodyRan = false

                val abort = coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val stale = async {
                        runCatching {
                            Suspendo.workflow(wf, ParkedBeforeFenceTouch(j, parked, release, parkOnTouchNumber = 3)) {
                                step("a") { """{"a":1}""" } // Completed — skipped, guarded read
                                step("b") {
                                    staleBodyRan = true
                                    """{"b":"resurrected"}"""
                                }
                            }
                        }
                    }
                    // Parked between the anchoring touch and step b's lookup
                    // read; the kill commits while the stale invocation holds
                    // no locks. Releasing lets the read proceed (reads are never
                    // fence-checked) — the abort lands at step b's markRunning.
                    parked.await()
                    j.kill(wf) shouldBe AdminWriteResult.ACCEPTED
                    release.complete(Unit)
                    stale.await().exceptionOrNull()
                }

                abort.shouldBeInstanceOf<WorkflowFenceChangedException>()
                abort.workflowId shouldBe wf
                staleBodyRan shouldBe false
                // The killed step row stands exactly as the kill left it.
                TestPostgres.storedRow(StepRef(wf, "b")).let {
                    it.status shouldBe "FAILED"
                    it.errorMessage shouldBe "killed by admin"
                    it.retryable shouldBe false
                }
                // The killed header verdict stands at fence 2 (one bump per
                // kill: the seed's and the race window's) — the resurrection
                // (header RUNNING, step COMPLETED with the stale body's result)
                // this issue reported is gone at the table level.
                TestPostgres.storedWorkflow(wf).let {
                    it.status shouldBe "FAILED"
                    it.fence shouldBe 2
                }
            }

            test("storage level: a kill mid-handler leaves the queue boundary fenced at the table") {
                val j = journal()
                val q = "fence-queue-${UUID.randomUUID()}"
                Suspendo.enqueue(j, q, "work").shouldBeInstanceOf<EnqueueResult.Accepted>()
                val item = checkNotNull(
                    j.claimNextItem(q, maxConcurrency = 1, workerId = "w", leaseDuration = Duration.ofSeconds(30)),
                )
                val wf = item.workflowId
                // The handler is step-less, so the kill's refusal has no leases
                // to consult — only the header fallback: seed a header so the
                // run is admin-addressable and the fence has an anchor to move.
                j.markWorkflowFailed(wf)

                val handlerStarted = CompletableDeferred<Unit>()
                val releaseHandler = CompletableDeferred<Unit>()
                val spec = QueueSpec<String>(q, maxConcurrency = 1) {
                    handlerStarted.complete(Unit)
                    releaseHandler.await()
                }
                val poller = QueuePoller(journal = j, queues = listOf(spec))

                coroutineScope {
                    val execution = async { poller.executeClaimed(spec, item) }
                    handlerStarted.await() // the boundary observation already happened
                    j.kill(wf) shouldBe AdminWriteResult.ACCEPTED
                    releaseHandler.complete(Unit)
                    execution.await() // the handler succeeds — the boundary decides
                }

                // The kill's verdict stands; the boundary header write was
                // fenced off — while the item verdict committed normally.
                TestPostgres.storedWorkflow(wf).let {
                    it.status shouldBe "FAILED"
                    it.fence shouldBe 1
                }
                j.getQueueItem(item.itemId)?.status shouldBe QueueItemStatus.COMPLETED
            }
        }
    }

    /** A pooled journal wired the way a host app wires it in production. */
    private fun journal(): PostgresJournal =
        PostgresJournal(TestPostgres.dataSource, WorkerId("fence-223-${UUID.randomUUID()}"), leaseDuration = 30.seconds)

    /**
     * Seeds one quiescent killed run under [wf]: step a COMPLETED (a kill never
     * touches completed steps), step b RUNNING whose lease already expired —
     * then the kill: b FAILED non-retryable `"killed by admin"`, header FAILED.
     */
    private suspend fun seedKilledRun(journal: PostgresJournal, wf: WorkflowId) {
        journal.markRunning(StepRef(wf, "a"))
        journal.complete(StepRef(wf, "a"), StepOutcome.Completed("""{"a":1}"""))
        journal.markRunning(StepRef(wf, "b"))
        TestPostgres.shiftLease(StepRef(wf, "b"), -1) // expired — the run is quiescent
        journal.kill(wf) shouldBe AdminWriteResult.ACCEPTED
    }
}

/**
 * The race seam (the run-start-vs-prune contract's construction): parks the
 * replayed invocation **before** the [parkOnTouchNumber]-th guarded touch
 * delegates — the first touch already anchored the fence — so the admin write
 * commits while the invocation holds no locks and no transaction.
 */
private class ParkedBeforeFenceTouch(
    private val delegate: Journal,
    private val parked: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
    private val parkOnTouchNumber: Int,
) : Journal by delegate {

    private var touchCount = 0

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touchCount++
        if (touchCount == parkOnTouchNumber) {
            parked.complete(Unit)
            release.await()
        }
        return delegate.touchWorkflowHeader(workflowId)
    }
}
