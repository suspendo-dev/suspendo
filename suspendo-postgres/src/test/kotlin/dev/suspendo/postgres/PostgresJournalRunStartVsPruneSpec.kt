package dev.suspendo.postgres

import dev.suspendo.core.Journal
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowHistoryPrunedException
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRetentionJournalContract.Companion.PRUNE_RETENTION
import dev.suspendo.test.AbstractRunStartVsPruneContract
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * The run-start vs prune contract ([AbstractRunStartVsPruneContract], D20 /
 * issue #140) against [PostgresJournal] on Testcontainers, plus one
 * storage-level probe of the flipped reproduction: the aborted replay leaves
 * **zero rows** in `suspendo_step_journal` and **no row** in
 * `suspendo_workflows` — the resurrection PR #143 observed is gone at the
 * table level, not only behind the journal API.
 *
 * The pruning seam is the delegating `Journal` from the contract (pure
 * coroutine handshakes — no sleeps, no timing races); aging happens in
 * database time ([TestPostgres.ageWorkflowHeaders], the D4/D5 clock contract).
 */
class PostgresJournalRunStartVsPruneSpec : AbstractRunStartVsPruneContract(
    newJournal = {
        if (TestPostgres.available) {
            PostgresJournal(TestPostgres.dataSource, WorkerId("runstart-140-${UUID.randomUUID()}"), leaseDuration = 30.seconds)
        } else {
            null
        }
    },
    ageHeaders = { ids, olderThan -> TestPostgres.ageWorkflowHeaders(ids, olderThan) },
) {

    init {
        if (TestPostgres.available) {
            // Global count assertions (the prune scan has no workflow filter),
            // so every test starts from an empty journal.
            beforeEach { TestPostgres.truncateAll() }

            test("storage level: the aborted replay leaves no journal rows and no run-header row") {
                val j = journal()
                val wf = WorkflowId("repro-140-storage-${UUID.randomUUID()}")
                firstRunCompletesAFailsB(j, wf)
                TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                var abort: Throwable? = null
                coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val replay = async {
                        runCatching {
                            Suspendo.workflow(wf, ParkedBeforeTouch(j, parked, release), block = abBody())
                        }
                    }
                    // Parked before the replay's second guarded touch; re-aging
                    // restores the header state the prune's decision reads and the
                    // prune commits while the replay holds no locks.
                    parked.await()
                    TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)
                    Suspendo.prune(j, PRUNE_RETENTION, batchSize = 10).prunedRuns shouldBe 1
                    release.complete(Unit)
                    abort = replay.await().exceptionOrNull()
                }

                abort.shouldBeInstanceOf<WorkflowHistoryPrunedException>()
                TestPostgres.findWorkflow(wf).shouldBeNull()
                TestPostgres.journalRowCount(StepRef(wf, "a")) shouldBe 0
                TestPostgres.journalRowCount(StepRef(wf, "b")) shouldBe 0
            }
        }
    }

    /** A pooled journal wired the way a host app wires it in production. */
    private fun journal(): PostgresJournal =
        PostgresJournal(TestPostgres.dataSource, WorkerId("runstart-140-${UUID.randomUUID()}"), leaseDuration = 30.seconds)

    /**
     * Run 1 under [wf]: step a completes, step b fails (single attempt, so the
     * invocation rethrows the original error) and the host finalizes the header
     * FAILED — ordinary replay failures never reach the header
     * ([PostgresJournal.markWorkflowFailed] is the explicit terminal lever).
     */
    private suspend fun firstRunCompletesAFailsB(journal: PostgresJournal, wf: WorkflowId) {
        val failure = runCatching {
            Suspendo.workflow(wf, journal) {
                step("a") { """{"a":1}""" }
                step("b") { error("boom") }
            }
        }
        failure.exceptionOrNull().shouldBeInstanceOf<IllegalStateException>()
        journal.markWorkflowFailed(wf)
    }
}

/**
 * The storage probe's park seam (the same construction as the shared
 * contract's): parks the replayed invocation before its second guarded touch
 * delegates — the first touch observed the history — so the prune's decision
 * reads the re-aged header while the replay holds no locks and no transaction.
 */
private class ParkedBeforeTouch(
    private val delegate: PostgresJournal,
    private val parked: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
) : Journal by delegate {

    private var touchCount = 0

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touchCount++
        if (touchCount == 2) {
            parked.complete(Unit)
            release.await()
        }
        return delegate.touchWorkflowHeader(workflowId)
    }
}

/** The deterministic A→B replay body of the storage probe. */
private fun abBody(): suspend WorkflowContext.() -> String? = {
    step("a") { """{"a":1}""" }
    step("b") { """{"b":2}""" }
}
