package dev.suspendo.postgres

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunSummary
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.SQLException
import java.time.OffsetDateTime
import javax.sql.DataSource
import kotlin.time.Duration

/** Classpath location of the DDL creating the journal table; apply it before use. */
public const val JOURNAL_DDL_RESOURCE: String = "db/V1__create_step_journal.sql"

/**
 * RUNNING marks the attempt now in flight: absent rows insert attempt 1,
 * RUNNING rows count one more attempt (crash + replay), FAILED rows return to
 * RUNNING (failed is not terminal — the next attempt re-executes) with their
 * recorded failure cleared. Only COMPLETED rows are never touched — the
 * recorded result of a completed step is terminal.
 */
private val MARK_RUNNING = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.RUNNING.name}', now(), ?, now() + (? * interval '1 millisecond'))
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.RUNNING.name}', payload = NULL, error_message = NULL, retryable = NULL,
        attempt = $TABLE_NAME.attempt + 1, updated_at = now(),
        leased_by = EXCLUDED.leased_by, lease_until = EXCLUDED.lease_until
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * COMPLETED is journal-exactly-once: absent, RUNNING, or FAILED rows
 * transition to COMPLETED with the given payload (a failed record is not
 * terminal — the re-attempt's completion supersedes it), while an existing
 * COMPLETED row is left untouched: a duplicate completion can never overwrite
 * the recorded result — the racing loser's DO UPDATE branch is filtered out
 * by the WHERE, and both workers read back the winner's payload.
 */
private val COMPLETE_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, payload, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.COMPLETED.name}', CAST(? AS jsonb), now(), NULL, NULL)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.COMPLETED.name}', payload = CAST(? AS jsonb), error_message = NULL,
        retryable = NULL, updated_at = now(), leased_by = NULL, lease_until = NULL
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * FAILED upserts unconditionally (matching InMemoryJournal: fail overwrites
 * whatever was recorded) and clears any result payload — a failed row keeps
 * no result.
 */
private val FAIL_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, error_message, retryable, attempt, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.FAILED.name}', ?, ?, ?, now(), NULL, NULL)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.FAILED.name}', payload = NULL, error_message = ?, retryable = ?, attempt = ?,
        updated_at = now(), leased_by = NULL, lease_until = NULL
""".trimIndent()

private val CLAIM_NEXT = """
    WITH candidate AS (
        SELECT workflow_id, step_name
        FROM $TABLE_NAME
        WHERE status <> '${StepStatus.COMPLETED.name}' AND (lease_until IS NULL OR lease_until <= now())
        ORDER BY lease_until ASC NULLS FIRST, updated_at ASC
        FOR UPDATE SKIP LOCKED
        LIMIT 1
    )
    UPDATE $TABLE_NAME j
    SET leased_by = ?, lease_until = now() + (? * interval '1 millisecond'), updated_at = now()
    FROM candidate
    WHERE j.workflow_id = candidate.workflow_id AND j.step_name = candidate.step_name
    RETURNING j.workflow_id, j.step_name, j.attempt, j.leased_by, j.lease_until
""".trimIndent()

private val RENEW_STEP_LEASE = """
    UPDATE $TABLE_NAME
    SET lease_until = now() + (? * interval '1 millisecond'), updated_at = now()
    WHERE workflow_id = ? AND step_name = ? AND leased_by = ?
      AND status <> '${StepStatus.COMPLETED.name}' AND lease_until > now()
""".trimIndent()

private val RENEW_WORKFLOW_LEASE = """
    UPDATE $TABLE_NAME
    SET lease_until = now() + (? * interval '1 millisecond'), updated_at = now()
    WHERE workflow_id = ? AND leased_by = ?
      AND status <> '${StepStatus.COMPLETED.name}' AND lease_until > now()
""".trimIndent()

private val STATUS_COUNTS = """
    SELECT status, count(*) AS row_count
    FROM $TABLE_NAME
    GROUP BY status
""".trimIndent()

/**
 * One row per workflow run: pivoted per-status counts (`FILTER`, so statuses
 * without rows come back as 0 and are dropped in Kotlin), the latest row
 * write as last activity, and the run's lease judged by database time — only
 * unexpired leases (`lease_until > now()`) surface. `ORDER BY workflow_id`
 * pins the deterministic listing order.
 */
private val RUN_LISTING = """
    SELECT workflow_id,
           count(*) FILTER (WHERE status = '${StepStatus.RUNNING.name}') AS running_count,
           count(*) FILTER (WHERE status = '${StepStatus.COMPLETED.name}') AS completed_count,
           count(*) FILTER (WHERE status = '${StepStatus.FAILED.name}') AS failed_count,
           max(updated_at) AS last_activity_at,
           max(leased_by) FILTER (WHERE lease_until > now()) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > now()) AS lease_until
    FROM $TABLE_NAME
    GROUP BY workflow_id
    ORDER BY workflow_id ASC
""".trimIndent()

/**
 * [Journal] implementation on Postgres over plain JDBC — no ORM (design notes,
 * D3).
 *
 * Threading: every JDBC call runs inside `withContext(Dispatchers.IO)`, the
 * coroutine dispatcher reserved for blocking IO, so journal calls are safe to
 * await from any dispatcher, including the engine's worker coroutines.
 *
 * Connection config is supplied by the host as a [DataSource] (a pool such as
 * HikariCP in production); this module owns no pool and no connection beyond
 * the per-operation `use` blocks. Transactions run at the default READ
 * COMMITTED level — the completion race is resolved by the unique index and
 * the ON CONFLICT guard, which re-check the committed row.
 *
 * Clock contract (D4/D5): the journal never reads or stores application time.
 * Every `updated_at` and `lease_until` is written by Postgres via `now()`, so
 * lease and timer queries compare timestamps against database time only.
 *
 * Payloads are stored as `jsonb`: they must be valid JSON, Postgres normalizes
 * the formatting (content is preserved), and a failure's detail lives in
 * `error_message`/`retryable` columns instead of the payload.
 *
 * Apply [JOURNAL_DDL_RESOURCE] before use — the module never auto-migrates.
 */
// TooManyFunctions: the class implements two interfaces — the full journal
// protocol (Journal) plus the optional read capabilities StepStatusCounts
// (issue #20) and RunListing (issue #26) — so its nine public operations are
// the combined surface, not bloat.
@Suppress("TooManyFunctions")
public class PostgresJournal(
    internal val dataSource: DataSource,
    public val workerId: WorkerId = WorkerId.random(),
    public val leaseDuration: Duration = LeasePolicy.DEFAULT_LEASE_DURATION,
) : Journal, StepStatusCounts, RunListing {

    init {
        require(leaseDuration.inWholeMilliseconds > 0) { "leaseDuration must be at least 1ms, got $leaseDuration" }
    }

    /** Returns the recorded outcome; `null` while the step is RUNNING or unknown. */
    override suspend fun lookup(ref: StepRef): StepOutcome? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            readOutcome(connection, ref)?.toOutcome()
        }
    }

    /** Records or re-counts the attempt now in flight and leases it; only a COMPLETED record is left untouched. */
    override suspend fun markRunning(ref: StepRef) {
        transaction(dataSource) { connection ->
            connection.prepareStatement(MARK_RUNNING).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, workerId.value)
                statement.setLong(4, leaseDuration.inWholeMilliseconds)
                statement.executeUpdate()
            }
        }
    }

    /**
     * Journals the completed outcome in one transaction: the guarded upsert
     * above plus a read-back of the committed row in the same transaction —
     * two racing workers observe the same recorded result, and the read-back
     * failing to find a row means the journal is corrupt (loud failure).
     *
     * An existing COMPLETED record is terminal and never overwritten; a
     * FAILED record (or a RUNNING attempt) is superseded by this completion.
     */
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        val recorded = transaction(dataSource) { connection ->
            connection.prepareStatement(COMPLETE_STEP).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, outcome.payload)
                statement.setString(4, outcome.payload)
                statement.executeUpdate()
            }
            readOutcome(connection, ref)
        }
        checkNotNull(recorded) { "journal row for $ref disappeared after completion" }
    }

    /** Journals the failure unconditionally; a failed row keeps no result payload or lease. */
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        transaction(dataSource) { connection ->
            connection.prepareStatement(FAIL_STEP).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, outcome.message)
                statement.setBoolean(4, outcome.retryable)
                statement.setInt(5, outcome.attempt)
                statement.setString(6, outcome.message)
                statement.setBoolean(7, outcome.retryable)
                statement.setInt(8, outcome.attempt)
                statement.executeUpdate()
            }
        }
    }

    /** Claims one due or lease-expired non-terminal step via `FOR UPDATE SKIP LOCKED` (D5). */
    public suspend fun claimNext(
        claimant: WorkerId = workerId,
        duration: Duration = leaseDuration,
    ): ClaimedRun? {
        require(duration.inWholeMilliseconds > 0) { "lease duration must be at least 1ms, got $duration" }
        return transaction(dataSource) { connection ->
            connection.prepareStatement(CLAIM_NEXT).use { statement ->
                statement.setString(1, claimant.value)
                statement.setLong(2, duration.inWholeMilliseconds)
                statement.executeQuery().use { rows -> if (rows.next()) rows.toClaimedRun() else null }
            }
        }
    }

    /** Extends an active, unexpired step lease still owned by [claimant]; returns `true` if renewed. */
    public suspend fun renewLease(
        ref: StepRef,
        claimant: WorkerId = workerId,
        duration: Duration = leaseDuration,
    ): Boolean {
        require(duration.inWholeMilliseconds > 0) { "lease duration must be at least 1ms, got $duration" }
        return transaction(dataSource) { connection ->
            connection.prepareStatement(RENEW_STEP_LEASE).use { statement ->
                statement.setLong(1, duration.inWholeMilliseconds)
                statement.setString(2, ref.workflowId.value)
                statement.setString(3, ref.name)
                statement.setString(4, claimant.value)
                statement.executeUpdate() > 0
            }
        }
    }

    /** Extends any active non-terminal step lease for [workflowId] still owned by [claimant]. */
    public suspend fun renewWorkflowLease(
        workflowId: WorkflowId,
        claimant: WorkerId = workerId,
        duration: Duration = leaseDuration,
    ): Boolean {
        require(duration.inWholeMilliseconds > 0) { "lease duration must be at least 1ms, got $duration" }
        return transaction(dataSource) { connection ->
            connection.prepareStatement(RENEW_WORKFLOW_LEASE).use { statement ->
                statement.setLong(1, duration.inWholeMilliseconds)
                statement.setString(2, workflowId.value)
                statement.setString(3, claimant.value)
                statement.executeUpdate() > 0
            }
        }
    }

    /**
     * Counts journal rows per status in one grouped scan — the read side of
     * the optional [StepStatusCounts] capability (issue #20). Statuses without
     * rows are absent from the result (SQL `GROUP BY` semantics); a status
     * written by something other than this journal fails loudly, mirroring the
     * corrupt-row guard in [JournalRow.toOutcome].
     */
    override suspend fun statusCounts(): Map<StepStatus, Int> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(STATUS_COUNTS).use { statement ->
                statement.executeQuery().use { rows ->
                    buildMap {
                        while (rows.next()) {
                            val statusName = rows.getString("status")
                            val status = StepStatus.entries.firstOrNull { it.name == statusName }
                                ?: error("corrupt journal row: unknown status '$statusName'")
                            put(status, rows.getInt("row_count"))
                        }
                    }
                }
            }
        }
    }

    /**
     * Lists every run in one grouped scan — the read side of the optional
     * [RunListing] capability (issue #26). Statuses without rows are absent
     * from a run's counts (SQL `GROUP BY` semantics); the lease pair reflects
     * only unexpired leases (judged by Postgres `now()`, the database clock
     * contract), and runs are ordered by workflow id ascending.
     */
    override suspend fun runs(): List<RunSummary> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(RUN_LISTING).use { statement ->
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) {
                            add(
                                RunSummary(
                                    workflowId = WorkflowId(rows.getString("workflow_id")),
                                    statusCounts = buildMap {
                                        rows.getInt("running_count").takeIf { it > 0 }?.let { put(StepStatus.RUNNING, it) }
                                        rows.getInt("completed_count").takeIf { it > 0 }?.let { put(StepStatus.COMPLETED, it) }
                                        rows.getInt("failed_count").takeIf { it > 0 }?.let { put(StepStatus.FAILED, it) }
                                    },
                                    lastActivityAt = rows.getObject("last_activity_at", OffsetDateTime::class.java).toInstant(),
                                    leasedBy = rows.getString("leased_by"),
                                    leaseUntil = rows.getObject("lease_until", OffsetDateTime::class.java)?.toInstant(),
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Runs [block] as one database transaction on a pooled connection, committing
 * on success and rolling back on failure. JDBC is blocking, hence Dispatchers.IO.
 */
private suspend fun <T> transaction(dataSource: DataSource, block: (Connection) -> T): T =
    withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                result
            } catch (failure: SQLException) {
                rollbackAndRethrow(connection, failure)
            }
        }
    }

/** Rolls back, rethrows the original failure with any rollback failure attached. */
private fun rollbackAndRethrow(connection: Connection, failure: SQLException): Nothing {
    try {
        connection.rollback()
    } catch (rollbackFailure: SQLException) {
        failure.addSuppressed(rollbackFailure)
    }
    throw failure
}
