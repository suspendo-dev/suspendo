package dev.suspendo.postgres

import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.time.Duration

/**
 * Adopts orphaned workflows from [PostgresJournal] via Postgres row leases
 * (`FOR UPDATE SKIP LOCKED`, design notes D5 — no coordinator process).
 *
 * Lease expiry is judged strictly by Postgres `now()`. [awaitInterval] is
 * injectable so tests can drive poll and heartbeat ticks with zero real sleeps.
 *
 * Workflow terminality (issue #60): a replay whose body returns normally
 * finalizes the run-header via [PostgresJournal.markWorkflowCompleted] — the
 * engine's verdict, not a count of completed rows — so [PostgresJournal.claimNext]
 * stops claiming rows the replayed body no longer calls (a step deleted
 * upstream between deploys), eliminating the infinite re-claim loop. Ordinary
 * replay failures are not workflow-level verdicts: failed step rows stay
 * claimable (retry-by-readoption, the D5 contract); a run only stops being
 * adopted when its header is finalized — admin `kill`, or an explicit host
 * call to [PostgresJournal.markWorkflowFailed].
 */
public class PostgresWorker(
    private val journal: PostgresJournal,
    private val policy: LeasePolicy = LeasePolicy(leaseDuration = journal.leaseDuration),
    private val awaitInterval: suspend (Duration) -> Unit = { delay(it) },
    private val workflow: suspend WorkflowContext.() -> Unit,
) {
    private val executionJournal: PostgresJournal =
        if (journal.leaseDuration == policy.leaseDuration) {
            journal
        } else {
            PostgresJournal(journal.dataSource, journal.workerId, policy.leaseDuration)
        }

    /** Claims at most one due/expired run and replays it with a bounded lease heartbeat. */
    public suspend fun adoptOnce(): ClaimedRun? {
        val claimed = executionJournal.claimNext(executionJournal.workerId, policy.leaseDuration) ?: return null
        runWithHeartbeat(claimed.workflowId)
        return claimed
    }

    /** Polls and adopts runs until cancelled, pausing [LeasePolicy.adoptionInterval] when idle or on error. */
    public suspend fun run(onError: (WorkflowId, Throwable) -> Unit = { _, _ -> }) {
        while (currentCoroutineContext().isActive) {
            if (!adoptSafely(onError)) awaitInterval(policy.adoptionInterval)
        }
    }

    private suspend fun adoptSafely(onError: (WorkflowId, Throwable) -> Unit): Boolean {
        val claimed = executionJournal.claimNext(executionJournal.workerId, policy.leaseDuration) ?: return false
        val outcome = runCatching { runWithHeartbeat(claimed.workflowId) }
        outcome.onFailure { cause ->
            if (cause is CancellationException) throw cause
            onError(claimed.workflowId, cause)
        }
        return outcome.isSuccess
    }

    private suspend fun runWithHeartbeat(workflowId: WorkflowId) = coroutineScope {
        val heartbeat = launch {
            while (isActive) {
                awaitInterval(policy.heartbeatInterval)
                executionJournal.renewWorkflowLease(workflowId, executionJournal.workerId, policy.leaseDuration)
            }
        }
        try {
            Suspendo.workflow(workflowId, executionJournal) {
                workflow()
                // A normal return is the workflow-level verdict COMPLETED (issue
                // #60): claimNext stops claiming this run's remaining rows, so a
                // journaled step the body no longer calls is orphaned once, never
                // re-claimed forever. The verdict is a journaled-context call now
                // (guarded replay start, D20; issue #140): a run whose journal
                // was pruned mid-invocation aborts here instead of resurrecting
                // a header over the emptied history.
                finalizeRun { executionJournal.markWorkflowCompleted(workflowId) }
            }
        } finally {
            heartbeat.cancel()
        }
    }
}
