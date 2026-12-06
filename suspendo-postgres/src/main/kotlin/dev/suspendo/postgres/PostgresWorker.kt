package dev.suspendo.postgres

import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.WorkflowYieldedException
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
 *
 * Journal execution rule (issue #205): the journal you pass is the journal
 * that executes — the worker never substitutes its own instance. A
 * [PostgresJournal] subclass is honoured verbatim: its overrides run in the
 * claim, heartbeat-renewal, and replay paths. A subclass whose
 * [leaseDuration][PostgresJournal.leaseDuration] differs from
 * [LeasePolicy.leaseDuration] fails fast at construction with
 * [IllegalArgumentException] — the worker will not pay for the policy's
 * duration guarantee by silently rebuilding the subclass into a plain journal
 * that drops the overrides; pass the policy's duration to the journal or drop
 * the subclass. A plain (non-subclass) journal keeps the rebuild: given a
 * differing policy duration, the worker executes a plain `PostgresJournal`
 * carrying [LeasePolicy.leaseDuration], so engine-written step leases match
 * the policy.
 */
public class PostgresWorker(
    private val journal: PostgresJournal,
    private val policy: LeasePolicy = LeasePolicy(leaseDuration = journal.leaseDuration),
    private val awaitInterval: suspend (Duration) -> Unit = { delay(it) },
    private val workflow: suspend WorkflowContext.() -> Unit,
) {
    // The subclass seam issue #200 opened (an override visible to the
    // consumer — e.g. the heartbeat spec's failure-injecting
    // `renewWorkflowLease`): the worker executes the journal it was given,
    // verbatim (issue #205).
    private val journalIsSubclassed: Boolean = journal.javaClass != PostgresJournal::class.java

    init {
        // The rebuild below exists to guarantee policy.leaseDuration on the
        // execution path; for a subclassed journal that guarantee must not be
        // paid for by silently dropping the subclass's overrides (issue #205).
        if (journalIsSubclassed && journal.leaseDuration != policy.leaseDuration) {
            throw IllegalArgumentException(
                "journal is a PostgresJournal subclass with leaseDuration ${journal.leaseDuration}; " +
                    "PostgresWorker(policy.leaseDuration=${policy.leaseDuration}) would silently rebuild it — " +
                    "pass the policy's duration to the journal or drop the subclass",
            )
        }
    }

    private val executionJournal: PostgresJournal =
        if (!journalIsSubclassed && journal.leaseDuration != policy.leaseDuration) {
            // Plain journal + differing policy duration: today's rebuild stays
            // (no behaviour change for non-subclass users). A subclassed
            // journal never lands here — the init block fails fast first.
            PostgresJournal(journal.dataSource, journal.workerId, policy.leaseDuration)
        } else {
            journal
        }

    /**
     * Claims at most one due/expired run and replays it with a bounded lease
     * heartbeat. A failed renewal never aborts the replayed run (issue #179):
     * the heartbeat keeps ticking — the next tick may succeed — and if
     * renewals keep failing until the lease expires, another worker adopts
     * the run (the documented at-least-once contract). Unlike [run] there is
     * no error callback here, so a renewal failure is only observable as a
     * stale lease. A replay that yields (a durable wait, issue #180) returns
     * the claim normally — a sleeping run is not a failure; every other
     * replay failure still propagates to the caller.
     */
    public suspend fun adoptOnce(): ClaimedRun? {
        val claimed = executionJournal.claimNext(executionJournal.workerId, policy.leaseDuration) ?: return null
        runCatching { runWithHeartbeat(claimed.workflowId) }.onFailure { cause ->
            if (cause !is WorkflowYieldedException) throw cause
        }
        return claimed
    }

    /**
     * Polls and adopts runs until cancelled, pausing [LeasePolicy.adoptionInterval]
     * when idle or on error. A replay that yields (a durable wait — `delayUntil`
     * or `awaitSignal`, issue #180) is a sleeping run, not a failed one: no
     * [onError] call and no pause — the journaled wait is what wakes the run.
     * A failed heartbeat renewal never aborts the adopted run (issue #179):
     * the failure is reported through [onError] and the heartbeat keeps
     * ticking — the next tick may succeed. If renewals keep failing until the
     * lease expires, another worker adopts the run (the documented
     * at-least-once contract).
     */
    public suspend fun run(onError: (WorkflowId, Throwable) -> Unit = { _, _ -> }) {
        while (currentCoroutineContext().isActive) {
            if (!adoptSafely(onError)) awaitInterval(policy.adoptionInterval)
        }
    }

    private suspend fun adoptSafely(onError: (WorkflowId, Throwable) -> Unit): Boolean {
        val claimed = executionJournal.claimNext(executionJournal.workerId, policy.leaseDuration) ?: return false
        return runCatching { runWithHeartbeat(claimed.workflowId, onError) }.fold(
            onSuccess = { true },
            onFailure = { cause ->
                when (cause) {
                    is CancellationException -> throw cause
                    // A yielded run is asleep, not failed (issue #180): the
                    // journaled wait is what wakes it — no onError, and the
                    // loop keeps polling instead of idling, the same special
                    // case the queue and schedule pollers make at their
                    // invocation boundaries.
                    is WorkflowYieldedException -> true
                    else -> {
                        onError(claimed.workflowId, cause)
                        false
                    }
                }
            },
        )
    }

    private suspend fun runWithHeartbeat(
        workflowId: WorkflowId,
        onError: (WorkflowId, Throwable) -> Unit = { _, _ -> },
    ) = coroutineScope {
        val heartbeat = launch {
            while (isActive) {
                awaitInterval(policy.heartbeatInterval)
                runCatching {
                    executionJournal.renewWorkflowLease(workflowId, executionJournal.workerId, policy.leaseDuration)
                }.onFailure { cause ->
                    // One failed renewal never aborts a healthy in-flight run
                    // (issue #179): report it to the host and keep ticking —
                    // the next tick may succeed. If renewals keep failing until
                    // the lease expires, another worker adopts the run (the
                    // documented at-least-once contract). Cancellation still
                    // stops the heartbeat immediately.
                    if (cause is CancellationException) throw cause
                    onError(workflowId, cause)
                }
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
