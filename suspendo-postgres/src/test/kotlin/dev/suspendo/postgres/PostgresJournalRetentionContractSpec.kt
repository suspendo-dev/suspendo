package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRetentionJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.collections.shouldContainExactly
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.sql.SQLException
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/**
 * Shared [AbstractRetentionJournalContract] (D20) against real Postgres
 * (Testcontainers), plus the Postgres-only invariants: the retry-vs-prune race
 * under real concurrency, the database-clock cutoff, crash-mid-prune rollback,
 * and the V8 index pair.
 */
class PostgresJournalRetentionContractSpec : AbstractRetentionJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    ageHeaders = { ids, olderThan -> TestPostgres.ageWorkflowHeaders(ids, olderThan) },
) {

    init {
        if (TestPostgres.available) {
            // The retention contract asserts global counts (countPrunable has no
            // workflow filter), so every test starts from an empty journal.
            beforeEach { TestPostgres.truncateAll() }

            test("V8 ships exactly the two retention indexes; the module never auto-migrates") {
                TestPostgres.retentionIndexNames() shouldContainExactly setOf(
                    "suspendo_workflows_prunable",
                    "suspendo_signals_workflow",
                )
            }

            test("prune judges the cutoff by the database clock, never an application-supplied instant") {
                val j = journal()
                val past = WorkflowId("retention-db-past-${UUID.randomUUID()}")
                val fresh = WorkflowId("retention-db-fresh-${UUID.randomUUID()}")
                seedFailedRun(j, past)
                seedFailedRun(j, fresh)
                TestPostgres.shiftWorkflowUpdatedAt(past, offsetSeconds = -5400) // 90 minutes ago
                TestPostgres.shiftWorkflowUpdatedAt(fresh, offsetSeconds = -600) // 10 minutes ago

                val result = j.prune(PRUNE_RETENTION, batchSize = 10)

                result.prunedRuns shouldBe 1
                TestPostgres.findWorkflow(past).shouldBeNull()
                TestPostgres.findWorkflow(fresh).shouldNotBeNull()
                TestPostgres.storedRow(StepRef(fresh, "charge")).shouldNotBeNull()

                // Only the database clock decides: aging the fresh run past the
                // cutoff in SQL makes the next prune remove it.
                TestPostgres.shiftWorkflowUpdatedAt(fresh, offsetSeconds = -5400)
                val second = j.prune(PRUNE_RETENTION, batchSize = 10)
                second.prunedRuns shouldBe 1
                TestPostgres.findWorkflow(fresh).shouldBeNull()
            }

            test("concurrent AdminWriteOps.retry and prune of the same FAILED run: exactly one wins, a lost prune leaves children intact") {
                val pruner = PostgresJournal(TestPostgres.dataSource)
                coroutineScope {
                    repeat(5) { attempt ->
                        val wf = WorkflowId("retention-race-$attempt-${UUID.randomUUID()}")
                        seedFailedRun(journal(), wf)
                        TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                        // Both contenders released simultaneously on separate pooled
                        // connections: Postgres serializes them on the run's row locks.
                        val gate = CompletableDeferred<Unit>()
                        val retrier = PostgresJournal(TestPostgres.dataSource)
                        val retryCall = async { gate.await(); retrier.retry(wf) }
                        val pruneCall = async { gate.await(); pruner.prune(PRUNE_RETENTION, batchSize = 10) }
                        gate.complete(Unit)
                        val retryResult = retryCall.await()
                        val pruneResult = pruneCall.await()

                        val header = TestPostgres.findWorkflow(wf)
                        if (retryResult == AdminWriteResult.ACCEPTED) {
                            // The retry won: the prune rolled the run's transaction
                            // back — the header is back to RUNNING and every child
                            // survived (no orphans, nothing half-deleted).
                            header.shouldNotBeNull()
                            header.status shouldBe StepStatus.RUNNING.name
                            pruneResult.prunedRuns shouldBe 0
                            TestPostgres.storedRow(StepRef(wf, "charge")).status shouldBe StepStatus.COMPLETED.name
                            TestPostgres.storedRow(StepRef(wf, "notify")).status shouldBe StepStatus.FAILED.name
                        } else {
                            // The prune won: the header is gone and the retry's
                            // step-row lock saw zero rows — it answered NOT_FOUND and
                            // its header write never resurrected a pruned run.
                            retryResult shouldBe AdminWriteResult.NOT_FOUND
                            header.shouldBeNull()
                            pruneResult.prunedRuns shouldBe 1
                        }
                    }
                }
            }

            test("a crash mid-prune rolls the whole run's transaction back and the next prune cleans it") {
                val wf = WorkflowId("retention-crash-${UUID.randomUUID()}")
                seedFailedRun(journal(), wf)
                TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                // Deterministic crash window: the header delete — the run's last
                // statement — raises until the test lifts the block. Hyphens in the
                // workflow id are sanitized away: the trigger name must be a plain
                // SQL identifier.
                val blocker = "suspendo_block_prune_" + wf.value.replace(Regex("[^a-zA-Z0-9]"), "_")
                TestPostgres.withConnection { connection ->
                    connection.createStatement().use { statement ->
                        statement.execute(
                            "CREATE FUNCTION $blocker() RETURNS trigger AS \$\$ " +
                                "BEGIN RAISE EXCEPTION 'simulated crash mid-prune'; END; \$\$ LANGUAGE plpgsql",
                        )
                        statement.execute(
                            "CREATE TRIGGER $blocker BEFORE DELETE ON $WORKFLOW_TABLE_NAME " +
                                "FOR EACH ROW WHEN (OLD.workflow_id = '$wf') EXECUTE FUNCTION $blocker()",
                        )
                    }
                }
                try {
                    shouldThrow<SQLException> {
                        journal().prune(PRUNE_RETENTION, batchSize = 10)
                    }
                    // Rolled back atomically: the header — deleted last — is still
                    // there, and so is every child it was never outlived by.
                    TestPostgres.findWorkflow(wf).shouldNotBeNull()
                    TestPostgres.storedRow(StepRef(wf, "charge")).shouldNotBeNull()
                    TestPostgres.storedRow(StepRef(wf, "notify")).shouldNotBeNull()
                } finally {
                    TestPostgres.withConnection { connection ->
                        connection.createStatement().use { statement ->
                            statement.execute("DROP TRIGGER IF EXISTS $blocker ON $WORKFLOW_TABLE_NAME")
                            statement.execute("DROP FUNCTION IF EXISTS $blocker()")
                        }
                    }
                }

                val second = journal().prune(PRUNE_RETENTION, batchSize = 10)
                second.prunedRuns shouldBe 1
                second.stepsDeleted shouldBe 2
                TestPostgres.findWorkflow(wf).shouldBeNull()
            }
        }
    }

    /** A pooled journal wired the way a host app wires it in production. */
    private fun journal(): PostgresJournal =
        PostgresJournal(TestPostgres.dataSource, WorkerId("retention-${UUID.randomUUID()}"), leaseDuration = 30.seconds)

    /**
     * Seeds one terminal `FAILED` run with two step rows (one `COMPLETED`, one
     * non-retryable `FAILED`) and finalizes its header — the retry-vs-prune
     * contender shape (retry reopens exactly this).
     */
    private suspend fun seedFailedRun(journal: PostgresJournal, wf: WorkflowId) {
        journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"paid":true}"""))
        journal.fail(StepRef(wf, "notify"), StepOutcome.Failed("boom", retryable = false))
        journal.markWorkflowFailed(wf)
    }
}
