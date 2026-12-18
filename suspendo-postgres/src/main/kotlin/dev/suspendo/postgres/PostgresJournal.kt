package dev.suspendo.postgres

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.EventJournal
import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.queueItemIdFromWorkflowId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSummary
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalRecord
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.WorkflowEventRecord
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.sql.DataSource
import kotlin.time.Duration

/** Classpath location of the V1 DDL creating the step, timer, and workflow tables; apply before use. */
public const val JOURNAL_DDL_RESOURCE: String = "db/V1__create_step_journal.sql"

/** Classpath location of the V2 DDL creating the side-effect intent table (D12); apply after V1. */
public const val SIDE_EFFECT_JOURNAL_DDL_RESOURCE: String = "db/V2__create_side_effect_journal.sql"

/** Classpath location of the V3 DDL creating the schedules table (D16); apply after V1. */
public const val SCHEDULES_DDL_RESOURCE: String = "db/V3__create_schedules.sql"

/** Classpath location of the V4 DDL creating the signals and signal-waits tables (D17); apply after V1. */
public const val SIGNALS_DDL_RESOURCE: String = "db/V4__create_signals.sql"

/** Classpath location of the V5 DDL creating the durable queues table (D18); apply after V1. */
public const val QUEUES_DDL_RESOURCE: String = "db/V5__create_queue_items.sql"

/** Classpath location of the V6 DDL adding the queue failure-policy columns (D18, issue #106); apply after V5. */
public const val QUEUE_FAILURE_POLICY_DDL_RESOURCE: String = "db/V6__queue_item_failure_policy.sql"

/** Classpath location of the V7 DDL adding the update reply/expiry columns (D19, issue #112); apply after V4. */
public const val UPDATE_REPLIES_DDL_RESOURCE: String = "db/V7__update_replies.sql"

/** Classpath location of the V8 DDL adding the retention indexes (D20, issue #119); apply after V1 and V4. */
public const val RETENTION_DDL_RESOURCE: String = "db/V8__retention_indexes.sql"

/** Classpath location of the V9 DDL creating the outbound-events table (D21, issue #157); apply after V1. */
public const val EVENTS_DDL_RESOURCE: String = "db/V9__workflow_events.sql"

/** Classpath location of the V10 DDL adding the queue-controls columns and indexes (D22, issue #167); apply after V5 and V6. */
public const val QUEUE_CONTROLS_DDL_RESOURCE: String = "db/V10__queue_controls.sql"

/** Classpath location of the V11 DDL adding the run header's admin fence column (issue #223); apply after V10. */
public const val RUN_FENCE_DDL_RESOURCE: String = "db/V11__run_fence.sql"

/** Classpath location of the V12 DDL adding the step journal's schema-hash column (D10 v2, issue #267); apply after V1. */
public const val SCHEMA_HASH_DDL_RESOURCE: String = "db/V12__add_step_schema_hash.sql"

/** Classpath location of the V13 DDL adding the queue pause controls table (issue #291); apply after V12. */
public const val QUEUE_PAUSE_DDL_RESOURCE: String = "db/V13__queue_pause.sql"

/** Name of the timer journal table created by [JOURNAL_DDL_RESOURCE] (design notes, D4). */
internal const val TIMER_TABLE_NAME: String = "suspendo_timer_journal"

/** Name of the workflow run-header table created by [JOURNAL_DDL_RESOURCE] (issue #60). */
internal const val WORKFLOW_TABLE_NAME: String = "suspendo_workflows"

/**
 * The admin writes' run-header upsert (issue #60's header verdict store, now
 * carrying the #223 fence bump): `kill` finalizes a killed run, `retry`
 * reopens a finalized run. The verdict is unconditional (any prior verdict
 * is replaced) and the timestamp is written by Postgres `now()` only — the
 * DB-clock contract.
 *
 * The fence (issue #223) rides the same statement in two arms: a header the
 * admin write creates starts at fence 1 (the write itself is the first admin
 * verdict this header ever carried), and a conflict bumps the existing fence
 * by one — the monotone counter every admin write adds to, in its own
 * transaction. Engine writers (markRunning, markWorkflow*) must NOT bump:
 * they go through [UPSERT_WORKFLOW_HEADER_KEPT_FENCE].
 */
private val UPSERT_WORKFLOW_HEADER = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at, fence)
    VALUES (?, ?, now(), 1)
    ON CONFLICT (workflow_id) DO UPDATE
    SET status = EXCLUDED.status, updated_at = now(), fence = $WORKFLOW_TABLE_NAME.fence + 1
""".trimIndent()

/**
 * The engine writers' header upsert — the issue-#60 statement before #223:
 * the fence column is untouched (a fresh insert takes the column DEFAULT 0),
 * because an engine verdict is not an admin verdict and must never fence
 * another writer off.
 */
private val UPSERT_WORKFLOW_HEADER_KEPT_FENCE = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at)
    VALUES (?, ?, now())
    ON CONFLICT (workflow_id) DO UPDATE
    SET status = EXCLUDED.status, updated_at = now()
""".trimIndent()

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
 * by the WHERE, and both workers read back the winner's payload. The
 * completion carries the step's schema hash (D10 v2, issue #267): the
 * nullable `schema_hash` fingerprint of the decoded shape, written with every
 * new completion; a NULL hash stays legal only for pre-V12 rows.
 */
private val COMPLETE_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, payload, schema_hash, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.COMPLETED.name}', CAST(? AS jsonb), ?, now(), NULL, NULL)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.COMPLETED.name}', payload = CAST(? AS jsonb), schema_hash = ?, error_message = NULL,
        retryable = NULL, updated_at = now(), leased_by = NULL, lease_until = NULL
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * FAILED upserts absent, RUNNING, and FAILED rows and clears any result
 * payload — a failed row keeps no result. An existing COMPLETED row is
 * terminal and never overwritten (issue #177): a late failure from a stale
 * worker cannot erase the recorded result — the WHERE filters the DO UPDATE
 * branch, the same guard COMPLETE_STEP and MARK_RUNNING carry.
 */
private val FAIL_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, error_message, retryable, attempt, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.FAILED.name}', ?, ?, ?, now(), NULL, NULL)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.FAILED.name}', payload = NULL, error_message = ?, retryable = ?, attempt = ?,
        updated_at = now(), leased_by = NULL, lease_until = NULL
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

private const val KILLED_ERROR_MESSAGE = "killed by admin"

/** SQLSTATE class of the Postgres data exceptions that mean "not storable as jsonb" (issues #173/#191). */
private const val SQLSTATE_DATA_EXCEPTION_CLASS = "22"

/**
 * The guarded replay start's primitive (design notes, D20; issue #140) **and
 * the admin fence's handle** (issue #223): one statement freshening the
 * run-header's `updated_at` under the Postgres clock — no status change, no
 * lock held after the statement — and returning the row's `fence` in the same
 * statement, so the touch's freshness and the fence observation are atomic
 * (a kill committing between them is impossible). A touch committing after
 * a prune transaction's start defeats that prune's
 * `updated_at <= now() - retention` re-check (the run rolls back); a touch
 * arriving after it commits matches no row, which is the pruned-mid-replay
 * verdict the engine aborts on.
 */
private val TOUCH_WORKFLOW_HEADER = """
    UPDATE $WORKFLOW_TABLE_NAME SET updated_at = now() WHERE workflow_id = ?
    RETURNING fence
""".trimIndent()

/**
 * One PK probe against the run-header (issue #60) filters the candidate: a
 * step row whose workflow finished (COMPLETED) or was finalized (FAILED) is
 * never claimed, so an orphaned row a replayed body no longer calls cannot
 * loop through claim → lease expiry → re-claim. Rows without a header —
 * journals written before the table existed, or direct journal usage — are
 * headerless and stay claimable (the pre-#60 semantics, unchanged).
 */
private val CLAIM_NEXT = """
    WITH candidate AS (
        SELECT s.workflow_id, s.step_name
        FROM $TABLE_NAME s
        WHERE s.status <> '${StepStatus.COMPLETED.name}'
          AND NOT (s.status = '${StepStatus.FAILED.name}' AND s.retryable = false AND s.error_message = '$KILLED_ERROR_MESSAGE')
          AND (s.lease_until IS NULL OR s.lease_until <= now())
          AND NOT EXISTS (
              SELECT 1 FROM $WORKFLOW_TABLE_NAME w
              WHERE w.workflow_id = s.workflow_id
                AND w.status IN ('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')
          )
        ORDER BY s.lease_until ASC NULLS FIRST, s.updated_at ASC
        FOR UPDATE SKIP LOCKED
        LIMIT 1
    )
    UPDATE $TABLE_NAME j
    SET leased_by = ?, lease_until = now() + (? * interval '1 millisecond'), updated_at = now()
    FROM candidate
    WHERE j.workflow_id = candidate.workflow_id AND j.step_name = candidate.step_name
    RETURNING j.workflow_id, j.step_name, j.attempt, j.leased_by, j.lease_until
""".trimIndent()

private val LOCK_WORKFLOW_LEASES = """
    SELECT COALESCE(lease_until > now(), false) AS live_lease
    FROM $TABLE_NAME
    WHERE workflow_id = ?
    FOR UPDATE
""".trimIndent()

/** The admin-write fallback lock (issue #216): the header row of a step-less run. */
private val LOCK_WORKFLOW_HEADER = """
    SELECT workflow_id FROM $WORKFLOW_TABLE_NAME
    WHERE workflow_id = ?
    FOR UPDATE
""".trimIndent()

private val RETRY_RUN = """
    UPDATE $TABLE_NAME
    SET leased_by = NULL,
        lease_until = NULL,
        retryable = CASE WHEN status = '${StepStatus.FAILED.name}' THEN true ELSE retryable END,
        error_message = CASE WHEN error_message = '$KILLED_ERROR_MESSAGE' THEN NULL ELSE error_message END,
        updated_at = now()
    WHERE workflow_id = ? AND status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

private val KILL_RUN = """
    UPDATE $TABLE_NAME
    SET status = '${StepStatus.FAILED.name}',
        payload = NULL,
        error_message = '$KILLED_ERROR_MESSAGE',
        retryable = false,
        leased_by = NULL,
        lease_until = NULL,
        updated_at = now()
    WHERE workflow_id = ? AND status <> '${StepStatus.COMPLETED.name}'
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

/** Stores the record as given — the upsert replaces any prior record at the same timer ref. */
private val SCHEDULE_TIMER = """
    INSERT INTO $TIMER_TABLE_NAME (workflow_id, timer_name, due_at, status)
    VALUES (?, ?, ?, ?)
    ON CONFLICT (workflow_id, timer_name) DO UPDATE
    SET due_at = excluded.due_at, status = excluded.status
""".trimIndent()

private val LOOKUP_TIMER = """
    SELECT workflow_id, timer_name, due_at, status
    FROM $TIMER_TABLE_NAME
    WHERE workflow_id = ? AND timer_name = ?
""".trimIndent()

/**
 * The durable-sleep scan (design notes, D4): one indexed read over the
 * partial `SCHEDULED` index, deterministic delivery order, no mutation. The
 * deadline must have passed by **both** clocks that own the decision — the
 * scan's `?` instant (the protocol's delivery point, fed by the engine clock)
 * and Postgres `now()` (the D5 database-clock contract) — so a host ahead of
 * the database never fires a timer early, and a host behind only ever fires
 * late. A due record stays `SCHEDULED` until its resumed run consumes it via
 * [MARK_TIMER_FIRED], so delivery is at-least-once.
 */
private val POLL_DUE_TIMERS = """
    SELECT workflow_id, timer_name, due_at, status
    FROM $TIMER_TABLE_NAME
    WHERE status = '${TimerStatus.SCHEDULED.name}' AND due_at <= ? AND due_at <= now()
    ORDER BY due_at ASC, workflow_id ASC, timer_name ASC
""".trimIndent()

/** Idempotent consume: an already-FIRED row stays FIRED; an unknown ref matches no row. */
private val MARK_TIMER_FIRED = """
    UPDATE $TIMER_TABLE_NAME
    SET status = '${TimerStatus.FIRED.name}'
    WHERE workflow_id = ? AND timer_name = ?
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
internal val RUN_LISTING = """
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
 * The issue-#287 filter variants of [RUN_LISTING] — the cursor and the row
 * cap are applied **by this query** (`HAVING max(updated_at) > ?` — the
 * aggregate `last_activity_at` is not a column, so the cursor filters the
 * grouped result, not the rows — and `LIMIT ?`), never by trimming an
 * unbounded result in Kotlin (the #136 rule). Every variant keeps
 * [RUN_LISTING]'s `ORDER BY workflow_id ASC`, so a filtered listing returns
 * the first rows of the same deterministic order.
 */
internal val RUN_LISTING_SINCE = """
    SELECT workflow_id,
           count(*) FILTER (WHERE status = '${StepStatus.RUNNING.name}') AS running_count,
           count(*) FILTER (WHERE status = '${StepStatus.COMPLETED.name}') AS completed_count,
           count(*) FILTER (WHERE status = '${StepStatus.FAILED.name}') AS failed_count,
           max(updated_at) AS last_activity_at,
           max(leased_by) FILTER (WHERE lease_until > now()) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > now()) AS lease_until
    FROM $TABLE_NAME
    GROUP BY workflow_id
    HAVING max(updated_at) > ?
    ORDER BY workflow_id ASC
""".trimIndent()

internal val RUN_LISTING_LIMITED = """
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
    LIMIT ?
""".trimIndent()

internal val RUN_LISTING_SINCE_LIMITED = """
    SELECT workflow_id,
           count(*) FILTER (WHERE status = '${StepStatus.RUNNING.name}') AS running_count,
           count(*) FILTER (WHERE status = '${StepStatus.COMPLETED.name}') AS completed_count,
           count(*) FILTER (WHERE status = '${StepStatus.FAILED.name}') AS failed_count,
           max(updated_at) AS last_activity_at,
           max(leased_by) FILTER (WHERE lease_until > now()) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > now()) AS lease_until
    FROM $TABLE_NAME
    GROUP BY workflow_id
    HAVING max(updated_at) > ?
    ORDER BY workflow_id ASC
    LIMIT ?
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
 * Clock contract (D4/D5): lease times are owned strictly by the database —
 * every `updated_at` and `lease_until` is written by Postgres via `now()` and
 * compared against `now()` only, the application never passes those
 * timestamps. Timer rows carry the due instant the engine scheduled (the
 * `TimerRecord` the protocol hands over) and their delivery is additionally
 * gated by Postgres `now()` — see [pollDueTimers].
 *
 * Payloads are stored as `jsonb`: a payload Postgres accepts is stored as JSON
 * text (Postgres normalizes the formatting, content is preserved), while any
 * payload Postgres rejects (not valid JSON, or text containing U+0000) is
 * stored losslessly as the base64 raw-payload wrapper and unwrapped on every
 * read — every user-payload column round-trips any `String?` (D13 amendment,
 * issues #173/#191). A failure's detail lives in
 * `error_message`/`retryable` columns instead of the payload.
 *
 * Workflow run-header (issue #60 — the minimal D10 v2 run-header pulled
 * forward): the `suspendo_workflows` table records one workflow-level verdict
 * per run. `markRunning` keeps it RUNNING; [markWorkflowCompleted] finalizes a
 * replayed run whose body returned normally (the engine's verdict —
 * `PostgresWorker` calls it on every adopted replay); `kill`/`retry`
 * finalize/reopen it; [markWorkflowFailed] is the explicit terminal lever.
 * [claimNext] skips rows whose header is terminal, which is what eliminates
 * the deleted-step infinite re-claim loop. The header is a Postgres-journal
 * protocol, deliberately not part of the shared `Journal` contract yet —
 * `InMemoryJournal` and the testkit do not model workflow-level status (honest
 * limitation, tracked for the full D10 v2). Runs resumed by a `TimerPoller`
 * callback rather than adopted by a `PostgresWorker` keep their header RUNNING
 * even when their replay finishes — only adopted replays finalize the header.
 *
 * Apply [JOURNAL_DDL_RESOURCE] (plus [SIDE_EFFECT_JOURNAL_DDL_RESOURCE] for
 * `WorkflowContext.sideEffect`, D12, and [SCHEDULES_DDL_RESOURCE] for
 * scheduled workflows, D16) before use — the module never auto-migrates.
 *
 * Subclassed journals are executed as-is by `PostgresWorker` — it never
 * substitutes its own instance (issue #205); a subclass whose `leaseDuration`
 * conflicts with the worker's [LeasePolicy.leaseDuration] fails fast at
 * worker construction instead.
 */
// TooManyFunctions / LargeClass: the class implements Journal (steps + timers) plus optional
// capabilities StepStatusCounts, RunListing, RunQuery, AdminWriteOps, SideEffectJournal,
// ScheduleJournal, SignalJournal, QueueJournal, UpdateJournal, EventJournal, and RetentionOps.
@Suppress("TooManyFunctions", "LargeClass")
public open class PostgresJournal(
    internal val dataSource: DataSource,
    public val workerId: WorkerId = WorkerId.random(),
    public val leaseDuration: Duration = LeasePolicy.DEFAULT_LEASE_DURATION,
) : Journal, StepStatusCounts, RunListing, RunQuery, AdminWriteOps, SideEffectJournal, SignalJournal, QueueJournal,
    UpdateJournal,
    EventJournal,
    RetentionOps,
    ScheduleJournal by PostgresScheduleJournal(dataSource),
    SideEffectResolutionOps by PostgresSideEffectResolutionOps(dataSource) {

    init {
        require(leaseDuration.inWholeMilliseconds > 0) { "leaseDuration must be at least 1ms, got $leaseDuration" }
    }

    /** Returns the recorded outcome; `null` while the step is RUNNING or unknown. */
    override suspend fun lookup(ref: StepRef): StepOutcome? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            readOutcome(connection, ref)?.toOutcome()
        }
    }

    /**
     * Records or re-counts the attempt now in flight and leases it; only a
     * COMPLETED record is left untouched. The same transaction upserts the
     * workflow run-header (issue #60) to RUNNING — a run whose step is in
     * flight is a run in flight.
     */
    override suspend fun markRunning(ref: StepRef) {
        transaction(dataSource) { connection ->
            connection.prepareStatement(MARK_RUNNING).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, workerId.value)
                statement.setLong(4, leaseDuration.inWholeMilliseconds)
                statement.executeUpdate()
            }
            upsertWorkflowHeader(connection, ref.workflowId, StepStatus.RUNNING.name)
        }
    }

    /**
     * Journals the completed outcome in one transaction: the guarded upsert
     * above plus a read-back of the committed row in the same transaction —
     * two racing workers observe the same recorded result, and the read-back
     * failing to find a row means the journal is corrupt (loud failure).
     *
     * A payload Postgres rejects as `jsonb` (not valid JSON, or text containing
     * U+0000 — issue #173) is retried once as the lossless raw-payload wrapper
     * ([wrapRawPayload]) in a fresh transaction ([transactionWithPayload],
     * issue #191), so the body's result is never lost to a raw `SQLException`.
     * A payload Postgres accepts is stored exactly as before — the common path
     * runs the same two statements it always did (the upsert, then the
     * read-back) with no savepoint and no probe.
     *
     * An existing COMPLETED record is terminal and never overwritten; a
     * FAILED record (or a RUNNING attempt) is superseded by this completion.
     */
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        val recorded = transactionWithPayload(dataSource, outcome.payload) { connection, payload ->
            connection.prepareStatement(COMPLETE_STEP).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, payload)
                statement.setString(4, outcome.schemaHash)
                statement.setString(5, payload)
                statement.setString(6, outcome.schemaHash)
                statement.executeUpdate()
            }
            readOutcome(connection, ref)
        }
        checkNotNull(recorded) { "journal row for $ref disappeared after completion" }
    }

    /**
     * Journals the failure; a failed row keeps no result payload or lease. An
     * existing COMPLETED record is terminal and never overwritten (issue #177)
     * — a failure on it is a no-op, the winner's verdict stands.
     */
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

    /**
     * Claims one due or lease-expired non-terminal step via `FOR UPDATE SKIP
     * LOCKED` (D5). A step row whose workflow run-header is terminal —
     * COMPLETED or FAILED (issue #60) — is never claimed: the run has a
     * workflow-level verdict, so rows its replayed body no longer calls
     * cannot loop through claim → lease expiry → re-claim. Step rows without
     * a header (journals written before `suspendo_workflows` existed, or
     * direct journal usage) are headerless and stay claimable — the
     * pre-#60 semantics, unchanged.
     */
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

    /**
     * Records the workflow-level verdict COMPLETED for [workflowId] (issue
     * #60): [claimNext] skips every remaining non-completed step row of the
     * run. Called by `PostgresWorker` when a replayed body returns normally —
     * terminality is the engine's verdict (the body finishing), not a count
     * of completed rows, so rows the body no longer calls (a step deleted
     * upstream between deploys) stay in the journal as recorded and are never
     * claimed again. Idempotent; an unknown workflow id creates its header.
     */
    public override suspend fun markWorkflowCompleted(workflowId: WorkflowId): Unit =
        markWorkflow(workflowId, StepStatus.COMPLETED.name)

    /**
     * Records the workflow-level verdict FAILED for [workflowId] (issue #60):
     * [claimNext] skips every step row of the run from now on. This is the
     * terminal lever for a run that must stop being adopted — an explicit
     * host decision after bounded attempts, or the effect of admin `kill`,
     * which applies the same verdict in its own transaction. Ordinary replay
     * failures do **not** reach it: a failed step stays claimable by the
     * journal's own contract ("failed is not terminal — the next attempt
     * re-executes"), so automatic retry-by-readoption is preserved. The
     * header stores the status only — per-step failure detail lives in the
     * step rows; a host logs the failure's cause at its own call site.
     * Idempotent; an unknown workflow id creates its header.
     */
    public override suspend fun markWorkflowFailed(workflowId: WorkflowId): Unit =
        markWorkflow(workflowId, StepStatus.FAILED.name)

    /** Writes [status] as the run-header verdict for [workflowId]; one transaction ([UPSERT_WORKFLOW_HEADER]). */
    private suspend fun markWorkflow(workflowId: WorkflowId, status: String): Unit =
        transaction(dataSource) { connection ->
            upsertWorkflowHeader(connection, workflowId, status)
        }

    /**
     * Freshens [workflowId]'s run-header under the Postgres clock (design notes,
     * D20 — the guarded replay start, issue #140) and returns the fence verdict
     * (issue #223): a [WorkflowHeaderTouch] carrying the header's `fence` when a
     * header row exists (now freshened — the run's retention age has reset),
     * `null` when no header row exists. No status change; the engine aborts a
     * replay on the `null`-after-observation verdict instead of writing over
     * pruned history, and on a fence mismatch at a step write instead of
     * writing over an admin verdict.
     */
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(TOUCH_WORKFLOW_HEADER).use { statement ->
                statement.setString(1, workflowId.value)
                statement.executeQuery().use { rows -> if (rows.next()) WorkflowHeaderTouch(rows.getLong("fence")) else null }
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
    public open suspend fun renewWorkflowLease(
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

    /** Returns the timer recorded for [ref], or `null` if none was scheduled. */
    override suspend fun lookupTimer(ref: TimerRef): TimerRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(LOOKUP_TIMER).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.executeQuery().use { rows -> if (rows.next()) rows.toTimerRecord() else null }
            }
        }
    }

    /**
     * Stores [record] as given, replacing any prior record at the same
     * [TimerRef] (the engine only schedules a timer it observed absent, so
     * replays never overwrite a record they did not schedule). The upsert
     * runs in one transaction; the `(workflow_id, timer_name)` primary key is
     * the uniqueness guarantee behind the replace.
     */
    override suspend fun scheduleTimer(record: TimerRecord) {
        transaction(dataSource) { connection ->
            connection.prepareStatement(SCHEDULE_TIMER).use { statement ->
                statement.setString(1, record.ref.workflowId.value)
                statement.setString(2, record.ref.name)
                statement.setObject(3, OffsetDateTime.ofInstant(record.dueAt, ZoneOffset.UTC))
                statement.setString(4, record.status.name)
                statement.executeUpdate()
            }
        }
    }

    /**
     * Returns every `SCHEDULED` timer whose deadline has passed by both clocks
     * that own the delivery decision: the scan's [now] — the protocol's
     * delivery point, fed by the engine clock — and Postgres `now()`, the
     * database clock contract (D5). A host clock ahead of the database can
     * therefore never deliver a timer whose due time Postgres has not
     * confirmed, while a host behind only ever delivers late — never early.
     *
     * One indexed read over the partial `due_at WHERE status = 'SCHEDULED'`
     * index, ordered by due time then workflow id and name — the delivery
     * order of a scan is deterministic. The scan **never mutates**: a due
     * record stays `SCHEDULED` until its resumed run consumes it via
     * [markTimerFired], so delivery is at-least-once (a repeated scan
     * re-delivers a timer the resumed run has not consumed yet).
     */
    override suspend fun pollDueTimers(now: Instant): List<TimerRecord> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(POLL_DUE_TIMERS).use { statement ->
                statement.setObject(1, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
                statement.executeQuery().use { rows ->
                    buildList { while (rows.next()) add(rows.toTimerRecord()) }
                }
            }
        }
    }

    /**
     * Marks the timer at [ref] as [TimerStatus.FIRED] — consumed, never
     * polled again. Idempotent: firing an already-FIRED record leaves it
     * FIRED, and an unknown [TimerRef] is a no-op. The status flip is one
     * transactional update against the `(workflow_id, timer_name)` primary
     * key, so racing consumers serialize on the row.
     */
    override suspend fun markTimerFired(ref: TimerRef) {
        transaction(dataSource) { connection ->
            connection.prepareStatement(MARK_TIMER_FIRED).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.executeUpdate()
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
     *
     * The [filter] rides the same grouped scan (issue #287): the cursor is a
     * `HAVING max(updated_at) > ?` on the aggregate (the last activity is not
     * a column of the row table) and the cap a `LIMIT ?` — the query bounds
     * the result, the #136 rule; a non-positive [RunListFilter.limit] has
     * already failed fast in the filter's construction.
     */
    override suspend fun runs(filter: RunListFilter): List<RunSummary> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            connection.prepareStatement(runListingSql(filter)).use { statement ->
                statement.bindRunListingFilter(filter)
                statement.executeQuery().use { rows ->
                    buildList {
                        while (rows.next()) add(rows.toRunSummary())
                    }
                }
            }
        }
    }

    /** The listing statement for the `(since, limit)` filter shape: every variant orders by `workflow_id ASC`. */
    private fun runListingSql(filter: RunListFilter): String = when {
        filter.since != null && filter.limit != null -> RUN_LISTING_SINCE_LIMITED
        filter.since != null -> RUN_LISTING_SINCE
        filter.limit != null -> RUN_LISTING_LIMITED
        else -> RUN_LISTING
    }

    /**
     * Binds the `[filter]`'s parameters in statement order — the cursor
     * (when the variant has one), then the limit (when the variant has one).
     */
    private fun PreparedStatement.bindRunListingFilter(filter: RunListFilter) {
        var index = 1
        filter.since?.let { setObject(index++, OffsetDateTime.ofInstant(it, ZoneOffset.UTC)) }
        filter.limit?.let { setInt(index++, it) }
    }

    /**
     * The typed per-run snapshot over four per-table primary-key-prefix reads
     * (design notes, D24; issue #277) — the read side of the optional
     * [RunQuery] capability, pinned by the shared `AbstractRunQueryContract`.
     * A pure read: no [touchWorkflowHeader] (a touch would reset the retention
     * clock, D20 cost (b)), no fence check; `null` when no header and no child
     * rows exist (never started). See `PostgresRunQueryStore` for the read
     * shape.
     */
    override suspend fun queryRun(workflowId: WorkflowId): RunSnapshot? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresRunQueryStore.queryRun(connection, workflowId)
        }
    }

    /**
     * Clears any expired lease and marks failed steps retryable so a worker
     * can adopt [workflowId]; the run-header (issue #60) is reopened to
     * RUNNING in the same transaction — a retried run is claimable again even
     * if a previous kill had finalized its header. When [workflowId] is a
     * queue workflow id (`queue:<name>:<itemId>`, D18), the originating item
     * is derived (parsed from the end — queue names may contain colons) and
     * requeued PENDING in the same transaction (issue #216): otherwise the
     * reopened steps would have no worker left to claim them — the item stays
     * terminal and the retried run dies silently. The derivation is
     * best-effort and NOT_FOUND-tolerant: a queue-shaped id with no matching
     * item (or a non-queue id) still retries, and a PENDING/RUNNING/COMPLETED
     * item is left unchanged ([RequeueResult.NOT_TERMINAL]). Refuses with
     * [AdminWriteResult.LIVE_LEASE] if a worker currently holds an unexpired
     * lease — a live execution is never yanked.
     */
    override suspend fun retry(workflowId: WorkflowId): AdminWriteResult =
        runAdminWrite(workflowId, RETRY_RUN_PLAN)

    /**
     * Marks non-completed steps of [workflowId] as non-retryable failures and
     * clears any expired lease so [claimNext] never adopts the run again; the
     * run-header (issue #60) is finalized to FAILED in the same transaction —
     * the workflow-level mirror of the row-level kill. Refuses with
     * [AdminWriteResult.LIVE_LEASE] if a worker currently holds an unexpired
     * lease.
     */
    override suspend fun kill(workflowId: WorkflowId): AdminWriteResult =
        runAdminWrite(workflowId, KILL_RUN_PLAN)

    /** Returns the recorded side-effect row for [ref], or `null` if no intent was written (D12). */
    override suspend fun lookupSideEffect(ref: StepRef): SideEffectRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> readSideEffect(connection, ref) }
    }

    /** Atomically inserts an `INTENT_RECORDED` row if absent and returns the canonical record (D12). */
    override suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration =
        transaction(dataSource) { connection -> registerSideEffectIntent(connection, ref, idempotencyKey) }

    /** Guarded transition to `COMPLETED`; an existing `COMPLETED` row is terminal and untouched (D12). */
    override suspend fun completeSideEffect(ref: StepRef, payload: String?) {
        transactionWithPayload(dataSource, payload) { connection, payload ->
            updateSideEffectCompleted(connection, ref, payload)
        }
    }

    /** Records a known `FAILED` outcome; leaves an existing `COMPLETED` row untouched (D12). */
    override suspend fun failSideEffect(ref: StepRef, message: String?) {
        transaction(dataSource) { connection -> updateSideEffectFailed(connection, ref, message) }
    }

    /** Persists a `PENDING` signal, deduplicating on [idempotencyKey] and rejecting terminal workflows (D17). */
    @Suppress("LongParameterList") // overrides SignalJournal.sendSignal
    override suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
    ): SendSignalResult = transactionWithPayload(dataSource, payload) { connection, payload ->
        PostgresSignalStore.send(connection, SendSignalWrite(workflowId, signalName, payload, idempotencyKey))
    }

    /** Returns the recorded signal wait for [ref], or `null` if none was registered (D17). */
    override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> PostgresSignalStore.lookupWait(connection, ref) }
    }

    /** Atomically resolves, times out (gated by Postgres `now()`), or registers a signal wait (D17). */
    @Suppress("LongParameterList") // overrides SignalJournal.resolveOrRegisterWait
    override suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = transaction(dataSource) { connection ->
        PostgresSignalStore.resolveOrRegisterWait(connection, WaitResolutionWrite(ref, signalName, deadline, now))
    }

    /** Read-only wakeup scan returning `WAITING` waits with pending signals or Postgres-confirmed elapsed deadlines (D17). */
    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> PostgresSignalStore.pollDueWaits(connection, now) }
    }

    /** Lists recorded signals for [workflowId] ordered by `signal_id ASC` (D17). */
    override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection -> PostgresSignalStore.listSignals(connection, workflowId, signalName) }
        }

    /** Persists a `PENDING` update with terminal-header rejection, dedup, and `expires_at` bound (D19). */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdate
    override suspend fun sendUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateResult = transactionWithPayload(dataSource, payload) { connection, payload ->
        PostgresUpdateStore.send(
            connection,
            this,
            PostgresSendUpdateWrite(workflowId, updateName, payload, idempotencyKey, expiresAt),
        )
    }

    /**
     * Update-with-start (D24): the terminal check, the `RUNNING`-header claim, and the
     * `PENDING` update insert in one [transactionWithPayload] — the started run's
     * carried body is the caller's job (D1), never executed cross-process here.
     */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdateWithStart
    override suspend fun sendUpdateWithStart(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateWithStartResult = transactionWithPayload(dataSource, payload) { connection, payload ->
        PostgresUpdateStore.sendWithStart(
            connection,
            this,
            PostgresSendUpdateWrite(workflowId, updateName, payload, idempotencyKey, expiresAt),
        )
    }

    /** Records the reply onto the resolved wait row, first reply wins (D19). */
    override suspend fun recordUpdateReply(
        workflowId: WorkflowId,
        waitName: String,
        replyPayload: String?,
    ): UpdateReplyStatus = transactionWithPayload(dataSource, replyPayload) { connection, replyPayload ->
        PostgresUpdateStore.recordReply(connection, PostgresUpdateReplyWrite(workflowId, waitName, replyPayload))
    }

    /** Resolves [updateId] through its consumption record to the replying wait row (D19/D20). */
    override suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> PostgresUpdateStore.lookupReply(connection, updateId) }
    }

    /** Upserts the latest event row for `(workflowId, eventName)` — latest write wins, Postgres `now()` timestamps (D21). */
    override suspend fun publishEventRecord(
        workflowId: WorkflowId,
        eventName: String,
        payload: String?,
    ): WorkflowEventRecord = transactionWithPayload(dataSource, payload) { connection, payload ->
        PostgresEventStore.publish(connection, PostgresEventWrite(workflowId, eventName, payload))
    }

    /** One plain read of the latest event row, filtered by the [after] bookmark (D21). */
    override suspend fun pollLatestEvent(
        workflowId: WorkflowId,
        eventName: String,
        after: Instant?,
    ): WorkflowEventRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresEventStore.pollLatest(connection, workflowId, eventName, after)
        }
    }

    /** Persists a PENDING queue item, refusing past a declared [maxDepth] (D22, issue #167). */
    override suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult = transactionWithPayload(dataSource, payload) { connection, payload ->
        PostgresQueueStore.enqueue(connection, queueName, payload, deduplicationKey, priority, maxDepth)
    }

    @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: java.time.Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? {
        require(maxConcurrency > 0) { "maxConcurrency must be positive, got $maxConcurrency" }
        require(leaseDuration.toMillis() > 0) { "leaseDuration must be positive, got $leaseDuration" }
        require(maxLaunchesPerSecond == null || maxLaunchesPerSecond > 0) {
            "maxLaunchesPerSecond must be positive when given, got $maxLaunchesPerSecond"
        }
        return transaction(dataSource) { connection ->
            PostgresQueueStore.claimNextItem(connection, queueName, maxConcurrency, workerId, leaseDuration, maxLaunchesPerSecond)
        }
    }

    override suspend fun completeItem(itemId: QueueItemId) {
        transaction(dataSource) { connection ->
            PostgresQueueStore.finishItem(connection, itemId, QueueItemStatus.COMPLETED)
        }
    }

    override suspend fun failItem(itemId: QueueItemId) {
        transaction(dataSource) { connection ->
            PostgresQueueStore.finishItem(connection, itemId, QueueItemStatus.FAILED)
        }
    }

    override suspend fun retryItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        transaction(dataSource) { connection ->
            PostgresQueueStore.retryItem(connection, itemId, retryDelay)
        }
    }

    /**
     * Parks a RUNNING item to PENDING with its attempt budget untouched and a
     * DB-clock re-claim gate (issue #216) — the yield-park twin of
     * [retryItem]; the slot releases immediately (a PENDING row is not counted
     * by the claim gate's `COUNT_ACTIVE_RUNNING`).
     */
    override suspend fun parkItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        transaction(dataSource) { connection ->
            PostgresQueueStore.parkItem(connection, itemId, retryDelay)
        }
    }

    override suspend fun deadLetterItem(itemId: QueueItemId) {
        transaction(dataSource) { connection ->
            PostgresQueueStore.deadLetterItem(connection, itemId)
        }
    }

    /** Returns a terminal FAILED/DEAD item to PENDING at the FIFO tail (issue #122). */
    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = transaction(dataSource) { connection ->
        PostgresQueueStore.requeueItem(connection, itemId)
    }

    /**
     * Pauses claiming in [queueName] — the dispatch gate inside [claimNextItem]
     * (issue #291): the pause writes under the claim path's per-queue advisory lock,
     * so no claim reads a stale flag; enqueue stays unbounded.
     */
    override suspend fun pauseQueue(queueName: String): Boolean = transaction(dataSource) { connection ->
        PostgresQueueStore.pauseQueue(connection, queueName)
    }

    /** Clears [queueName]'s pause flag so claiming resumes (issue #291). */
    override suspend fun resumeQueue(queueName: String): Boolean = transaction(dataSource) { connection ->
        PostgresQueueStore.resumeQueue(connection, queueName)
    }

    /** The persisted pause flag read — an absent control row reads as not paused (issue #291). */
    override suspend fun isQueuePaused(queueName: String): Boolean = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresQueueStore.isPaused(connection, queueName)
        }
    }

    /** Bounded per-status item count for gauges and admin listings (issue #122). */
    override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long =
        withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                PostgresQueueStore.countQueueItems(connection, queueName, status)
            }
        }

    /** Returns the persisted queue item for [itemId], or `null` when it does not exist (D18, issue #108). */
    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresQueueStore.getQueueItem(connection, itemId)
        }
    }

    /** Lists queue items ordered by [QueueItemRecord.itemId], with an optional backend-side row cap (issue #136). */
    override suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresQueueStore.listQueueItems(connection, queueName, status, limit)
        }
    }

    override suspend fun queueDepth(queueName: String): Long = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection ->
            PostgresQueueStore.queueDepth(connection, queueName)
        }
    }

    /**
     * The cheap retention dry run (design notes, D20): the prunable-run count
     * computed entirely inside Postgres — `now() - retention` against the
     * run-header's last verdict write — never an application-supplied instant.
     */
    override suspend fun countPrunable(retention: java.time.Duration): Int {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        return withContext(Dispatchers.IO) {
            dataSource.connection.use { connection ->
                PostgresRetentionStore.countPrunable(connection, retention)
            }
        }
    }

    /**
     * Deletes at most [batchSize] prunable terminal runs, oldest header write
     * first (design notes, D20). Each run is deleted in **its own
     * transaction** — children first (taking their row locks), then the
     * header re-read under `FOR UPDATE` and deleted only if it is still
     * terminal and still past the cutoff — so a concurrent
     * [dev.suspendo.core.AdminWriteOps.retry] that flips the header to
     * RUNNING makes this prune roll that run's transaction back (children
     * restored, zero counts), and both paths' child-locks-before-header-lock
     * order keeps them deadlock-free. A crash mid-prune rolls the current
     * run's transaction back too: the header never goes before its children,
     * so the next prune simply re-selects the run. Requires the V8 retention
     * indexes ([RETENTION_DDL_RESOURCE]) — the module never auto-migrates.
     */
    override suspend fun prune(retention: java.time.Duration, batchSize: Int): PruneResult {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        require(batchSize > 0) { "batchSize must be positive, got $batchSize" }
        return withContext(Dispatchers.IO) {
            val candidates = dataSource.connection.use { connection ->
                PostgresRetentionStore.selectPrunableCandidates(connection, retention, batchSize)
            }
            var prunedRuns = 0
            var stepsDeleted = 0
            var timersDeleted = 0
            var signalsDeleted = 0
            var signalWaitsDeleted = 0
            var sideEffectsDeleted = 0
            var queueItemsDeleted = 0
            var eventsDeleted = 0
            for (workflowId in candidates) {
                // One transaction per run (D20): a null verdict aborts and rolls the
                // whole run's deletes back — children reappear, nothing is counted,
                // so a rolled-back run (retry-vs-prune loser, or a crash mid-prune)
                // never poisons the honest counts.
                val counts = abortableTransaction(dataSource) { connection ->
                    PostgresRetentionStore.pruneRun(connection, workflowId, retention)
                } ?: continue
                prunedRuns++
                stepsDeleted += counts.stepsDeleted
                timersDeleted += counts.timersDeleted
                signalsDeleted += counts.signalsDeleted
                signalWaitsDeleted += counts.signalWaitsDeleted
                sideEffectsDeleted += counts.sideEffectsDeleted
                queueItemsDeleted += counts.queueItemsDeleted
                eventsDeleted += counts.eventsDeleted
            }
            PruneResult(
                prunedRuns = prunedRuns,
                stepsDeleted = stepsDeleted,
                timersDeleted = timersDeleted,
                signalsDeleted = signalsDeleted,
                signalWaitsDeleted = signalWaitsDeleted,
                sideEffectsDeleted = sideEffectsDeleted,
                queueItemsDeleted = queueItemsDeleted,
                eventsDeleted = eventsDeleted,
            )
        }
    }

    private suspend fun runAdminWrite(workflowId: WorkflowId, plan: AdminWritePlan): AdminWriteResult =
        transaction(dataSource) { connection ->
            classifyAdminWriteRefusal(connection, workflowId)?.let { return@transaction it }
            connection.prepareStatement(plan.updateSql).use { statement ->
                statement.setString(1, workflowId.value)
                statement.executeUpdate()
            }
            upsertAdminWorkflowHeader(connection, workflowId, plan.headerStatus)
            if (plan.requeueOriginatingQueueItem) requeueOriginatingQueueItem(connection, workflowId)
            if (plan.deadLetterPendingQueueItem) deadLetterOriginatingQueueItem(connection, workflowId)
            AdminWriteResult.ACCEPTED
        }

    /**
     * The admin-write refusal, or `null` when the run may be mutated: locks the
     * run's step-row leases (`FOR UPDATE`, the retry-vs-prune serialization
     * order), refusing [AdminWriteResult.LIVE_LEASE] while an unexpired lease
     * is held and [AdminWriteResult.NOT_FOUND] when no step rows exist — with
     * the issue-#216 header fallback: a queue run whose handler used no steps
     * has no step rows to lock, but its boundary-written header makes it a
     * real, admin-addressable run, so the header row is locked before deciding
     * NOT_FOUND. A truly unknown id has neither.
     */
    private fun classifyAdminWriteRefusal(connection: Connection, workflowId: WorkflowId): AdminWriteResult? {
        val leases = lockStepLeases(connection, workflowId)
        val headerFound = leases.rows > 0 || lockWorkflowHeader(connection, workflowId)
        return when {
            !headerFound -> AdminWriteResult.NOT_FOUND
            leases.hasLiveLease -> AdminWriteResult.LIVE_LEASE
            else -> null
        }
    }

    /** Locks the run's step-row leases under `FOR UPDATE` and reports their count and liveness. */
    private fun lockStepLeases(connection: Connection, workflowId: WorkflowId): LeaseScan =
        connection.prepareStatement(LOCK_WORKFLOW_LEASES).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { resultSet -> scanLeaseRows(resultSet) }
        }

    /** Folds the lease-lock result set into its row count and liveness verdict. */
    private fun scanLeaseRows(resultSet: java.sql.ResultSet): LeaseScan {
        var rows = 0
        var hasLiveLease = false
        while (resultSet.next()) {
            rows++
            if (resultSet.getBoolean("live_lease")) hasLiveLease = true
        }
        return LeaseScan(rows, hasLiveLease)
    }

    /** Locks the run-header row under `FOR UPDATE`; `true` when it exists (the issue-#216 fallback). */
    private fun lockWorkflowHeader(connection: Connection, workflowId: WorkflowId): Boolean =
        connection.prepareStatement(LOCK_WORKFLOW_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows -> rows.next() }
        }

    /**
     * Issue #216, best-effort by contract: a queue workflow id requeues its
     * originating item so the reopened steps get a worker again; NOT_FOUND (no
     * such item) and NOT_TERMINAL (item already pending/live/completed) are
     * the tolerated no-ops, and a non-queue id parses to null — never a
     * failure.
     */
    private fun requeueOriginatingQueueItem(connection: Connection, workflowId: WorkflowId) {
        queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
            PostgresQueueStore.requeueItem(connection, itemId)
        }
    }

    /**
     * Issue #245, best-effort by contract: a queue workflow id whose item is
     * currently [dev.suspendo.core.QueueItemStatus.PENDING] — the parked item,
     * the fuel of the zombie park loop — is dead-lettered inside the kill's
     * transaction, so the deliberately unguarded next-pending claim arm never
     * re-claims a killed run's item. No item (non-queue id, unknown id) and any
     * non-PENDING status are the tolerated no-ops: a RUNNING item stays
     * untouched (that is #244's closed case — the adoption arm refuses it under
     * the terminal header), and the operator's [AdminWriteOps.retry] requeue arm
     * (the #216 derivation) remains the undo that re-admits the DEAD item.
     */
    private fun deadLetterOriginatingQueueItem(connection: Connection, workflowId: WorkflowId) {
        queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
            PostgresQueueStore.deadLetterPendingItem(connection, itemId)
        }
    }

    /** Writes [status] as the run-header verdict inside the caller's transaction ([UPSERT_WORKFLOW_HEADER_KEPT_FENCE]). */
    private fun upsertWorkflowHeader(connection: Connection, workflowId: WorkflowId, status: String) {
        connection.upsertWorkflowHeaderRow(workflowId, status)
    }

    /**
     * The admin write's fence bump (issue #223): writes the plan's header
     * verdict **and** advances the monotone fence in the caller's transaction —
     * one statement ([UPSERT_WORKFLOW_HEADER]), the same transaction that marks
     * the steps, so a stale writer can never observe the kill's marks without
     * the bumped fence, or the bumped fence without the marks.
     */
    private fun upsertAdminWorkflowHeader(connection: Connection, workflowId: WorkflowId, status: String) {
        connection.prepareStatement(UPSERT_WORKFLOW_HEADER).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setString(2, status)
            statement.executeUpdate()
        }
    }
}

/**
 * One admin write's what-to-apply: the step-row update statement, the
 * run-header verdict it writes, and which best-effort queue-item verdict joins
 * the same transaction — retry requeues its originating item (issue #216),
 * kill dead-letters it when it is currently parked PENDING (issue #245; a
 * parked item left PENDING would re-claim through the unguarded next-pending
 * arm and replay the killed run as a zombie park loop).
 */
private data class AdminWritePlan(
    val updateSql: String,
    val headerStatus: String,
    val requeueOriginatingQueueItem: Boolean,
    val deadLetterPendingQueueItem: Boolean,
)

/** The step-row lease lock's scan result: how many rows locked, and whether any lease is unexpired. */
private data class LeaseScan(val rows: Int, val hasLiveLease: Boolean)

/**
 * One grouped listing row ([RUN_LISTING] and its issue-#287 filter variants)
 * as a [RunSummary]: statuses without rows are absent (the pivoted counts
 * come back 0 and are dropped), mirroring the [StepStatusCounts] convention.
 */
internal fun ResultSet.toRunSummary(): RunSummary = RunSummary(
    workflowId = WorkflowId(getString("workflow_id")),
    statusCounts = buildMap {
        getInt("running_count").takeIf { it > 0 }?.let { put(StepStatus.RUNNING, it) }
        getInt("completed_count").takeIf { it > 0 }?.let { put(StepStatus.COMPLETED, it) }
        getInt("failed_count").takeIf { it > 0 }?.let { put(StepStatus.FAILED, it) }
    },
    lastActivityAt = getObject("last_activity_at", OffsetDateTime::class.java).toInstant(),
    leasedBy = getString("leased_by"),
    leaseUntil = getObject("lease_until", OffsetDateTime::class.java)?.toInstant(),
)

private val RETRY_RUN_PLAN = AdminWritePlan(
    RETRY_RUN,
    StepStatus.RUNNING.name,
    requeueOriginatingQueueItem = true,
    deadLetterPendingQueueItem = false,
)

private val KILL_RUN_PLAN = AdminWritePlan(
    KILL_RUN,
    StepStatus.FAILED.name,
    requeueOriginatingQueueItem = false,
    deadLetterPendingQueueItem = true,
)

/**
 * Writes [status] as the run-header verdict inside the caller's transaction
 * ([UPSERT_WORKFLOW_HEADER_KEPT_FENCE] — an engine verdict never bumps the
 * admin fence).
 */
internal fun Connection.upsertWorkflowHeaderRow(workflowId: WorkflowId, status: String) {
    prepareStatement(UPSERT_WORKFLOW_HEADER_KEPT_FENCE).use { statement ->
        statement.setString(1, workflowId.value)
        statement.setString(2, status)
        statement.executeUpdate()
    }
}

/**
 * Runs [block] as one database transaction on a pooled connection, committing
 * on success and rolling back on failure. JDBC is blocking, hence Dispatchers.IO.
 */
internal suspend fun <T> transaction(dataSource: DataSource, block: (Connection) -> T): T =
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

/**
 * Runs [block] as one database transaction binding a user payload into its
 * `jsonb` columns (issues #173/#191): the first run receives [payload] as
 * given, and when Postgres rejects it with a data exception (SQLSTATE class
 * 22 — not valid JSON, or text containing U+0000) the already-rolled-back
 * transaction runs once more with the lossless raw-payload wrapper
 * ([wrapRawPayload]); every read unwraps ([unwrapRawPayload]), so the round
 * trip is exact. The block must bind only the payload it receives, so a retry
 * re-stores the whole transaction's writes in the wrapped form. Any other
 * SQLSTATE, or a second failure, propagates unchanged. The common path pays
 * nothing: one transaction, no savepoint, no probe statement.
 */
internal suspend fun <T> transactionWithPayload(
    dataSource: DataSource,
    payload: String?,
    block: (Connection, String?) -> T,
): T =
    try {
        transaction(dataSource) { connection -> block(connection, payload) }
    } catch (failure: SQLException) {
        if (!failure.sqlState.orEmpty().startsWith(SQLSTATE_DATA_EXCEPTION_CLASS)) throw failure
        transaction(dataSource) { connection -> block(connection, payload?.let(::wrapRawPayload)) }
    }

/** Rolls back, rethrows the original failure with any rollback failure attached. */
internal fun rollbackAndRethrow(connection: Connection, failure: SQLException): Nothing {
    try {
        connection.rollback()
    } catch (rollbackFailure: SQLException) {
        failure.addSuppressed(rollbackFailure)
    }
    throw failure
}

/** Reads the timer row under the cursor as a [TimerRecord]. */
private fun ResultSet.toTimerRecord(): TimerRecord = TimerRecord(
    ref = TimerRef(WorkflowId(getString("workflow_id")), getString("timer_name")),
    dueAt = getObject("due_at", OffsetDateTime::class.java).toInstant(),
    status = toTimerStatus(getString("status")),
)

/**
 * Maps a stored status name to the protocol status; an unknown name means the
 * row was written by something other than this journal and fails loudly
 * (corrupt-journal guard, mirroring [JournalRow.toOutcome]).
 */
private fun toTimerStatus(statusName: String): TimerStatus =
    TimerStatus.entries.firstOrNull { it.name == statusName }
        ?: error("corrupt timer row: unknown status '$statusName'")
