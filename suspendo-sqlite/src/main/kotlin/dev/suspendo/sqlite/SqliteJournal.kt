package dev.suspendo.sqlite

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.Clock
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.EventJournal
import dev.suspendo.core.IntentRegistration
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSummary
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SideEffectJournal
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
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
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.UpdateReplyStatus
import dev.suspendo.core.WorkflowEventRecord
import dev.suspendo.core.queueItemIdFromWorkflowId
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.sqlite.SQLiteConfig
import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.sql.SQLException
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/** Classpath location of the DDL creating the journal tables, applied once at construction. */
public const val JOURNAL_DDL_RESOURCE: String = "db/V1__create_sqlite_journal.sql"

/**
 * The guarded replay start's primitive (design notes, D20; issue #140) **and
 * the admin fence's handle** (issue #223): one statement freshening the
 * run-header's `updated_at` to the journal's own
 * [Clock][dev.suspendo.core.Clock] — no status change, no lock held after the
 * statement (the embedded analogue of the Postgres journal's DB-clock touch).
 * A touch committing after a prune transaction's start defeats that prune's
 * cutoff re-check (the run rolls back); a touch arriving after it commits
 * matches no row, which is the pruned-mid-replay verdict the engine aborts on.
 * The fence rides the same `write{}` transaction as a read-back (SQLite's
 * no-RETURNING convention): freshness and fence observation are atomic —
 * SQLite serializes writers, so no admin write can interleave between them.
 */
private val TOUCH_WORKFLOW_HEADER = """
    UPDATE $WORKFLOW_TABLE_NAME SET updated_at = ? WHERE workflow_id = ?
""".trimIndent()

/** The fence read-back of the guarded touch (issue #223) — same transaction as [TOUCH_WORKFLOW_HEADER]. */
private val SELECT_WORKFLOW_FENCE = "SELECT fence FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

/**
 * RUNNING marks the attempt now in flight: absent rows insert attempt 1,
 * RUNNING rows count one more attempt (crash + replay), FAILED rows return to
 * RUNNING (failed is not terminal — the next attempt re-executes) with their
 * recorded failure cleared. Only COMPLETED rows are never touched — the
 * recorded result of a completed step is terminal. Timestamps are epoch
 * millis of the journal's [Clock]; the lease belongs to the writer running
 * this statement — `lease_until` is `now + leaseDuration`, an expiry, never
 * the bare duration (issue #175).
 */
private val MARK_RUNNING = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.RUNNING.name}', ?, ?, ?)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.RUNNING.name}', payload = NULL, error_message = NULL, retryable = NULL,
        attempt = $TABLE_NAME.attempt + 1, updated_at = ?,
        leased_by = excluded.leased_by, lease_until = excluded.lease_until
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * COMPLETED is journal-exactly-once: absent, RUNNING, or FAILED rows
 * transition to COMPLETED with the given payload (a failed record is not
 * terminal — the re-attempt's completion supersedes it), while an existing
 * COMPLETED row is left untouched: a duplicate completion can never overwrite
 * the recorded result — the racing loser's DO UPDATE branch is filtered out
 * by the WHERE, and both writers read back the winner's payload. The
 * completion carries the step's schema hash (D10 v2, issue #267): the
 * nullable `schema_hash` fingerprint of the decoded shape, written with every
 * new completion; a NULL hash stays legal only for pre-upgrade rows.
 */
private val COMPLETE_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, payload, $SCHEMA_HASH_COLUMN, updated_at)
    VALUES (?, ?, '${StepStatus.COMPLETED.name}', ?, ?, ?)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.COMPLETED.name}', payload = ?, $SCHEMA_HASH_COLUMN = ?, error_message = NULL,
        retryable = NULL, updated_at = ?, leased_by = NULL, lease_until = NULL
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * FAILED upserts absent, RUNNING, and FAILED rows and clears any result
 * payload — a failed row keeps no result and no lease. An existing COMPLETED
 * row is terminal and never overwritten (issue #177): a late failure from a
 * stale worker cannot erase the recorded result — the WHERE filters the DO
 * UPDATE branch, the same guard COMPLETE_STEP and MARK_RUNNING carry.
 */
private val FAIL_STEP = """
    INSERT INTO $TABLE_NAME (workflow_id, step_name, status, error_message, retryable, attempt, updated_at, leased_by, lease_until)
    VALUES (?, ?, '${StepStatus.FAILED.name}', ?, ?, ?, ?, NULL, NULL)
    ON CONFLICT (workflow_id, step_name) DO UPDATE
    SET status = '${StepStatus.FAILED.name}', payload = NULL, error_message = ?, retryable = ?, attempt = ?,
        updated_at = ?, leased_by = NULL, lease_until = NULL
    WHERE $TABLE_NAME.status <> '${StepStatus.COMPLETED.name}'
""".trimIndent()

/**
 * The claim scan (design notes, D5) runs inside a `BEGIN IMMEDIATE`
 * transaction — SQLite's single-writer rule makes the scan-then-lease pair
 * atomic, the analogue of `FOR UPDATE SKIP LOCKED` (issue #25). NULL sorts
 * first in SQLite ASC order, so unleased rows claim before leased ones, then
 * by `updated_at` — the stalest work first.
 *
 * The `NOT EXISTS` anti-join (issue #176, the SQLite twin of the Postgres #60
 * fix) excludes every step row whose run-header is terminal — COMPLETED or
 * FAILED (one PK probe per candidate on `suspendo_workflows`, so the scan
 * stays on the `suspendo_step_journal_due` index): an orphaned row a replayed
 * body no longer calls cannot loop claim → lease expiry → re-claim. Rows
 * without a header — journals written before the table existed, or direct
 * journal usage — are headerless and stay claimable (the pre-#60 semantics,
 * unchanged).
 */
internal val CLAIM_CANDIDATE = """
    SELECT s.workflow_id, s.step_name, s.attempt
    FROM $TABLE_NAME s
    WHERE s.status <> '${StepStatus.COMPLETED.name}' AND (s.lease_until IS NULL OR s.lease_until <= ?)
      AND NOT EXISTS (
          SELECT 1 FROM $WORKFLOW_TABLE_NAME w
          WHERE w.workflow_id = s.workflow_id
            AND w.status IN ('${StepStatus.COMPLETED.name}', '${StepStatus.FAILED.name}')
      )
    ORDER BY s.lease_until ASC, s.updated_at ASC
    LIMIT 1
""".trimIndent()

/** The lease write half of the claim — same `BEGIN IMMEDIATE` transaction as [CLAIM_CANDIDATE]. */
private val CLAIM_LEASE = """
    UPDATE $TABLE_NAME
    SET leased_by = ?, lease_until = ?, updated_at = ?
    WHERE workflow_id = ? AND step_name = ?
""".trimIndent()

private val RENEW_STEP_LEASE = """
    UPDATE $TABLE_NAME
    SET lease_until = ?, updated_at = ?
    WHERE workflow_id = ? AND step_name = ? AND leased_by = ?
      AND status <> '${StepStatus.COMPLETED.name}' AND lease_until > ?
""".trimIndent()

private val RENEW_WORKFLOW_LEASE = """
    UPDATE $TABLE_NAME
    SET lease_until = ?, updated_at = ?
    WHERE workflow_id = ? AND leased_by = ?
      AND status <> '${StepStatus.COMPLETED.name}' AND lease_until > ?
""".trimIndent()

private val STATUS_COUNTS = """
    SELECT status, count(*) AS row_count
    FROM $TABLE_NAME
    GROUP BY status
""".trimIndent()

/**
 * One row per workflow run — the read side of the optional [RunListing]
 * capability (issue #26; the SQLite backend gains it with the issue-#287
 * filters): pivoted per-status counts (`FILTER`, so statuses without rows
 * come back as 0 and are dropped in Kotlin), the latest row write as last
 * activity, and the run's lease judged by this journal's own [Clock] — the
 * embedded clock contract, the `?` instants bound as epoch millis. Only
 * unexpired leases surface, mirroring the Postgres listing's `now()` filter.
 * `ORDER BY workflow_id` pins the deterministic listing order.
 *
 * The issue-#287 filter variants apply the cursor and the row cap **in this
 * query** — `HAVING max(updated_at) > ?` (the aggregate `last_activity_at`
 * is not a column, so the cursor filters the grouped result, not the rows)
 * and `LIMIT ?` — never by trimming an unbounded result in Kotlin (the #136
 * rule). Parameter order is fixed: the two lease-cursor instants bound in the
 * `FILTER` clauses first, then the `since` instant, then the limit. Every
 * variant keeps the same deterministic order.
 */
internal val RUN_LISTING = """
    SELECT workflow_id,
           count(*) FILTER (WHERE status = '${StepStatus.RUNNING.name}') AS running_count,
           count(*) FILTER (WHERE status = '${StepStatus.COMPLETED.name}') AS completed_count,
           count(*) FILTER (WHERE status = '${StepStatus.FAILED.name}') AS failed_count,
           max(updated_at) AS last_activity_at,
           max(leased_by) FILTER (WHERE lease_until > ?) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > ?) AS lease_until
    FROM $TABLE_NAME
    GROUP BY workflow_id
    ORDER BY workflow_id ASC
""".trimIndent()

internal val RUN_LISTING_SINCE = """
    SELECT workflow_id,
           count(*) FILTER (WHERE status = '${StepStatus.RUNNING.name}') AS running_count,
           count(*) FILTER (WHERE status = '${StepStatus.COMPLETED.name}') AS completed_count,
           count(*) FILTER (WHERE status = '${StepStatus.FAILED.name}') AS failed_count,
           max(updated_at) AS last_activity_at,
           max(leased_by) FILTER (WHERE lease_until > ?) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > ?) AS lease_until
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
           max(leased_by) FILTER (WHERE lease_until > ?) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > ?) AS lease_until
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
           max(leased_by) FILTER (WHERE lease_until > ?) AS leased_by,
           max(lease_until) FILTER (WHERE lease_until > ?) AS lease_until
    FROM $TABLE_NAME
    GROUP BY workflow_id
    HAVING max(updated_at) > ?
    ORDER BY workflow_id ASC
    LIMIT ?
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

/** The scan never mutates — delivery stays at-least-once until markTimerFired. */
private val POLL_DUE_TIMERS = """
    SELECT workflow_id, timer_name, due_at, status
    FROM $TIMER_TABLE_NAME
    WHERE status = '${TimerStatus.SCHEDULED.name}' AND due_at <= ?
    ORDER BY due_at ASC, workflow_id ASC, timer_name ASC
""".trimIndent()

private val MARK_TIMER_FIRED = """
    UPDATE $TIMER_TABLE_NAME
    SET status = '${TimerStatus.FIRED.name}'
    WHERE workflow_id = ? AND timer_name = ?
""".trimIndent()

/**
 * [Journal] implementation on SQLite over plain JDBC (org.xerial:sqlite-jdbc)
 * — no ORM (design notes, D3). Implements the full protocol: steps (D3),
 * durable timers (D4), step leases with claim/renew (D5), write-ahead side
 * effects ([SideEffectJournal], D12), and the optional [StepStatusCounts]
 * capability (issue #20) — the "try Suspendo without a server" backend for dev
 * and small single-host deployments.
 *
 * Concurrency model (issue #25 — SQLite has no `FOR UPDATE SKIP LOCKED`):
 * every write runs in a `BEGIN IMMEDIATE` transaction — the SQLite write lock
 * is taken up front, so the claim's scan-then-lease pair cannot interleave
 * with another writer; contenders wait out the write lock on `busy_timeout`
 * and then read the freshly committed lease. Reads run outside the write
 * lock, and WAL journaling (file databases) keeps readers and the writer from
 * blocking each other. Supported deployment: one JVM process with any number
 * of worker coroutines; a few processes on one host work too (writers queue
 * on SQLite's file lock). See the module README for the honest limits.
 *
 * Threading: one journal instance owns exactly one connection, and every
 * operation serializes on a coroutine [Mutex], so a journal is safe to share
 * across coroutines. All JDBC calls run inside `withContext(Dispatchers.IO)`.
 *
 * Clock contract (D4/D5, divergence from PostgresJournal): SQLite is embedded
 * and has no separate database clock. The journal takes a [Clock]
 * (`Clock.system` by default) and writes/judges every `updated_at` and
 * `lease_until` against it; tests inject a virtual clock and move it — never
 * a real sleep.
 *
 * Payloads are stored verbatim as TEXT — no JSON validation (the Postgres
 * `jsonb` backend is the enforcing one); failures live in separate
 * `error_message`/`retryable` columns.
 *
 * The schema ([JOURNAL_DDL_RESOURCE], `CREATE ... IF NOT EXISTS`) is applied
 * once at construction — an embedded database needs zero setup, so unlike
 * PostgresJournal this backend auto-provisions by design. Construction opens
 * the connection and blocks briefly.
 */
// TooManyFunctions: the class implements the full journal protocol (Journal,
// which includes TimerJournal) plus the optional StepStatusCounts capability
// (issue #20), the RunListing capability with its #287 filters, the RunQuery
// snapshot capability (issue #277), the claim/renew lease surface, the
// RetentionOps prune surface (D20), and the EventJournal outbound-events
// surface (D21) — the combined optional-capability surface, not bloat.
@Suppress("TooManyFunctions", "LargeClass")
public class SqliteJournal(
    /** JDBC url of the database, e.g. `jdbc:sqlite::memory:` or a file path. */
    public val jdbcUrl: String,
    public val workerId: WorkerId = WorkerId.random(),
    public val leaseDuration: Duration = DEFAULT_LEASE_DURATION,
    public val clock: Clock = Clock.system,
) : Journal,
    StepStatusCounts,
    RunListing,
    RunQuery,
    SideEffectJournal,
    SideEffectResolutionOps,
    ScheduleJournal,
    SignalJournal,
    UpdateJournal,
    QueueJournal,
    EventJournal,
    RetentionOps,
    AutoCloseable {

    private val mutex = Mutex()

    private val connection: Connection

    init {
        require(leaseDuration.inWholeMilliseconds > 0) { "leaseDuration must be at least 1ms, got $leaseDuration" }
        connection = openSqliteConnection(jdbcUrl)
        ensureSqliteSchema(connection)
    }

    /** Returns the recorded outcome; `null` while the step is RUNNING or unknown. */
    override suspend fun lookup(ref: StepRef): StepOutcome? = read { database ->
        readOutcome(database, ref)?.toOutcome()
    }

    /** Records or re-counts the attempt now in flight and leases it; only a COMPLETED record is left untouched. */
    override suspend fun markRunning(ref: StepRef) {
        write { database ->
            val now = clock.now().toEpochMilli()
            database.prepareStatement(MARK_RUNNING).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setLong(3, now)
                statement.setString(4, workerId.value)
                statement.setLong(5, now + leaseDuration.inWholeMilliseconds)
                statement.setLong(6, now)
                statement.executeUpdate()
            }
            // A run whose step is in flight is a run in flight (issue #60): the
            // same transaction upserts the run-header to RUNNING — the
            // prune-excluded status and the guarded replay start's end marker
            // (design notes, D20; issue #140) — mirroring
            // PostgresJournal.markRunning.
            database.finishScheduledRunRow(ref.workflowId, StepStatus.RUNNING, now)
        }
    }

    /**
     * Freshens [workflowId]'s run-header on this journal's [Clock] (design
     * notes, D20 — the guarded replay start, issue #140) and returns the fence
     * verdict (issue #223): a [WorkflowHeaderTouch] carrying the header's
     * `fence` when a header row exists (now freshened — the run's retention age
     * has reset), `null` when no header row exists. No status change; the
     * engine aborts a replay on the `null`-after-observation verdict instead of
     * writing over pruned history, and on a fence mismatch at a step write
     * instead of writing over an admin verdict. The fence read-back runs in the
     * touch's own `write{}` transaction — SQLite serializes writers, so the
     * freshness and the fence observation are atomic.
     */
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = write { database ->
        val touched = database.prepareStatement(TOUCH_WORKFLOW_HEADER).use { statement ->
            statement.setLong(1, clock.now().toEpochMilli())
            statement.setString(2, workflowId.value)
            statement.executeUpdate()
        }
        if (touched == 0) return@write null
        database.prepareStatement(SELECT_WORKFLOW_FENCE).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "workflow header touch for $workflowId committed without a readable row" }
                WorkflowHeaderTouch(rows.getLong("fence"))
            }
        }
    }

    /**
     * Journals the completed outcome in one transaction: the guarded upsert
     * above plus a read-back of the committed row in the same transaction —
     * two racing writers observe the same recorded result, and the read-back
     * failing to find a row means the journal is corrupt (loud failure).
     *
     * An existing COMPLETED record is terminal and never overwritten; a
     * FAILED record (or a RUNNING attempt) is superseded by this completion.
     */
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
        val recorded = write { database ->
            val now = clock.now().toEpochMilli()
            database.prepareStatement(COMPLETE_STEP).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, outcome.payload)
                statement.setString(4, outcome.schemaHash)
                statement.setLong(5, now)
                statement.setString(6, outcome.payload)
                statement.setString(7, outcome.schemaHash)
                statement.setLong(8, now)
                statement.executeUpdate()
            }
            readOutcome(database, ref)
        }
        checkNotNull(recorded) { "journal row for $ref disappeared after completion" }
    }

    /**
     * Journals the failure; a failed row keeps no result payload or lease. An
     * existing COMPLETED record is terminal and never overwritten (issue #177)
     * — a failure on it is a no-op, the winner's verdict stands.
     */
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) {
        write { database ->
            val now = clock.now().toEpochMilli()
            database.prepareStatement(FAIL_STEP).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.setString(3, outcome.message)
                statement.setInt(4, if (outcome.retryable) 1 else 0)
                statement.setInt(5, outcome.attempt)
                statement.setLong(6, now)
                statement.setString(7, outcome.message)
                statement.setInt(8, if (outcome.retryable) 1 else 0)
                statement.setInt(9, outcome.attempt)
                statement.setLong(10, now)
                statement.executeUpdate()
            }
        }
    }

    /**
     * Claims one due or lease-expired non-terminal step: the candidate scan
     * and the lease write run in one `BEGIN IMMEDIATE` transaction, so among
     * all writers contending on this database exactly one claims the row
     * (SQLite serializes writers where Postgres uses `SKIP LOCKED`).
     */
    public suspend fun claimNext(
        claimant: WorkerId = workerId,
        duration: Duration = leaseDuration,
    ): ClaimedRun? {
        require(duration.inWholeMilliseconds > 0) { "lease duration must be at least 1ms, got $duration" }
        return write { database ->
            val now = clock.now()
            val leaseUntil = now.plusMillis(duration.inWholeMilliseconds)
            database.prepareStatement(CLAIM_CANDIDATE).use { statement ->
                statement.setLong(1, now.toEpochMilli())
                statement.executeQuery().use { rows ->
                    if (!rows.next()) return@write null
                    val claimed = rows.toClaimedRun(claimant, leaseUntil)
                    database.prepareStatement(CLAIM_LEASE).use { update ->
                        update.setString(1, claimant.value)
                        update.setLong(2, leaseUntil.toEpochMilli())
                        update.setLong(3, now.toEpochMilli())
                        update.setString(4, claimed.workflowId.value)
                        update.setString(5, claimed.stepName)
                        update.executeUpdate()
                    }
                    claimed
                }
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
        return write { database ->
            val now = clock.now()
            database.prepareStatement(RENEW_STEP_LEASE).use { statement ->
                statement.setLong(1, now.plusMillis(duration.inWholeMilliseconds).toEpochMilli())
                statement.setLong(2, now.toEpochMilli())
                statement.setString(3, ref.workflowId.value)
                statement.setString(4, ref.name)
                statement.setString(5, claimant.value)
                statement.setLong(6, now.toEpochMilli())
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
        return write { database ->
            val now = clock.now()
            database.prepareStatement(RENEW_WORKFLOW_LEASE).use { statement ->
                statement.setLong(1, now.plusMillis(duration.inWholeMilliseconds).toEpochMilli())
                statement.setLong(2, now.toEpochMilli())
                statement.setString(3, workflowId.value)
                statement.setString(4, claimant.value)
                statement.setLong(5, now.toEpochMilli())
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
    override suspend fun statusCounts(): Map<StepStatus, Int> = read { database ->
        database.prepareStatement(STATUS_COUNTS).use { statement ->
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

    /**
     * The typed per-run snapshot over four per-table primary-key-prefix reads
     * (design notes, D24; issue #277) — the read side of the optional
     * [RunQuery] capability, pinned by the shared `AbstractRunQueryContract`.
     * A pure read: no [touchWorkflowHeader] (a touch would reset the retention
     * clock, D20 cost (b)), no fence check; `null` when no header and no child
     * rows exist (never started). See `SqliteRunQueryStore` for the read shape.
     */
    override suspend fun queryRun(workflowId: WorkflowId): RunSnapshot? = read { database ->
        SqliteRunQueryStore.queryRun(database, workflowId)
    }

    /**
     * Lists every run in one grouped scan — the read side of the optional
     * [RunListing] capability (issue #26; this backend gains it together with
     * the issue-#287 filters). Statuses without rows are absent from a run's
     * counts (SQL `GROUP BY` semantics); the lease pair reflects only
     * unexpired leases judged by this journal's [Clock] (the embedded clock
     * contract), and runs are ordered by workflow id ascending.
     *
     * The [filter] rides the same grouped scan (issue #287): the cursor is a
     * `HAVING max(updated_at) > ?` on the aggregate (the last activity is not
     * a column of the row table) and the cap a `LIMIT ?` — the query bounds
     * the result, the #136 rule; a non-positive [RunListFilter.limit] has
     * already failed fast in the filter's construction.
     */
    override suspend fun runs(filter: RunListFilter): List<RunSummary> = read { database ->
        val now = clock.now().toEpochMilli()
        database.prepareStatement(runListingSql(filter)).use { statement ->
            var index = 1
            statement.setLong(index++, now)
            statement.setLong(index++, now)
            filter.since?.let { statement.setLong(index++, it.toEpochMilli()) }
            filter.limit?.let { statement.setInt(index++, it) }
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toRunSummary()) }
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

    /** Returns the timer recorded for [ref], or `null` if none was scheduled. */
    override suspend fun lookupTimer(ref: TimerRef): TimerRecord? = read { database ->
        database.prepareStatement(LOOKUP_TIMER).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                if (rows.next()) rows.toTimerRecord() else null
            }
        }
    }

    /**
     * Stores [record] as given, replacing any prior record at the same
     * [TimerRef] (the engine only schedules a timer it observed absent, so
     * replays never overwrite a record they did not schedule).
     */
    override suspend fun scheduleTimer(record: TimerRecord) {
        write { database ->
            database.prepareStatement(SCHEDULE_TIMER).use { statement ->
                statement.setString(1, record.ref.workflowId.value)
                statement.setString(2, record.ref.name)
                statement.setLong(3, record.dueAt.toEpochMilli())
                statement.setString(4, record.status.name)
                statement.executeUpdate()
            }
        }
    }

    /**
     * Returns every `SCHEDULED` timer whose due time is not after [now],
     * ordered by due time, then workflow id and name — the delivery order of a
     * scan is deterministic. The scan never mutates: a due record stays
     * `SCHEDULED` until its resumed run consumes it via [markTimerFired], so
     * delivery is at-least-once.
     */
    override suspend fun pollDueTimers(now: Instant): List<TimerRecord> = read { database ->
        database.prepareStatement(POLL_DUE_TIMERS).use { statement ->
            statement.setLong(1, now.toEpochMilli())
            statement.executeQuery().use { rows ->
                buildList { while (rows.next()) add(rows.toTimerRecord()) }
            }
        }
    }

    /** Marks the timer at [ref] as [TimerStatus.FIRED] — consumed, never polled again. Idempotent. */
    override suspend fun markTimerFired(ref: TimerRef) {
        write { database ->
            database.prepareStatement(MARK_TIMER_FIRED).use { statement ->
                statement.setString(1, ref.workflowId.value)
                statement.setString(2, ref.name)
                statement.executeUpdate()
            }
        }
    }

    /** Returns the recorded side-effect row for [ref], or `null` if no intent was written (D12). */
    override suspend fun lookupSideEffect(ref: StepRef): SideEffectRecord? = read { database ->
        readSideEffect(database, ref)
    }

    /** Atomically inserts an `INTENT_RECORDED` row if absent and returns the canonical record (D12). */
    override suspend fun recordIntent(ref: StepRef, idempotencyKey: String): IntentRegistration =
        write { database -> database.registerSideEffectIntent(ref, idempotencyKey, clock.now().toEpochMilli()) }

    /** Guarded transition to `COMPLETED`; an existing `COMPLETED` row is terminal and untouched (D12). */
    override suspend fun completeSideEffect(ref: StepRef, payload: String?) {
        write { database -> database.updateSideEffectCompleted(ref, payload, clock.now().toEpochMilli()) }
    }

    /** Records a known `FAILED` outcome; leaves an existing `COMPLETED` row untouched (D12). */
    override suspend fun failSideEffect(ref: StepRef, message: String?) {
        write { database -> database.updateSideEffectFailed(ref, message, clock.now().toEpochMilli()) }
    }

    /** Lists `INTENT_RECORDED` side effects ordered oldest-first (D12). */
    override suspend fun listUnknownSideEffects(): List<SideEffectRecord> = read { it.listUnknownSideEffects() }

    /** Counts `INTENT_RECORDED` side effects for observability gauges (D12). */
    override suspend fun countUnknownSideEffects(): Int = read { it.countUnknownSideEffects() }

    /** Lease-guarded operator resolution transitioning `INTENT_RECORDED` to `COMPLETED` (D12). */
    override suspend fun resolveCompleted(ref: StepRef, payload: String?): SideEffectResolutionResult =
        write { it.resolveSideEffectCompleted(ref, payload, clock.now().toEpochMilli()) }

    /** Lease-guarded operator resolution transitioning `INTENT_RECORDED` to `FAILED` (D12). */
    override suspend fun resolveFailed(ref: StepRef, message: String?): SideEffectResolutionResult =
        write { it.resolveSideEffectFailed(ref, message, clock.now().toEpochMilli()) }

    /** Lease-guarded operator resolution clearing `INTENT_RECORDED` so replay retries from scratch (D12). */
    override suspend fun allowRetry(ref: StepRef): SideEffectResolutionResult =
        write { it.allowSideEffectRetry(ref, clock.now().toEpochMilli()) }

    /** Reconciles [spec] at [now] inside a serialized `BEGIN IMMEDIATE` transaction (D16). */
    override suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord =
        write { database -> SqliteScheduleStore.upsert(database, spec, now) }

    /** Returns the persisted schedule record for [id], or `null` if absent (D16). */
    override suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord? =
        read { database -> SqliteScheduleStore.lookup(database, id) }

    /** Lists all persisted schedules ordered by id ascending (D16). */
    override suspend fun listSchedules(): List<ScheduleRecord> =
        read { database -> SqliteScheduleStore.list(database) }

    /** Pauses an `ACTIVE` schedule without touching running workflows (D16). */
    override suspend fun pauseSchedule(id: ScheduleId): Boolean =
        write { database -> SqliteScheduleStore.pause(database, id, clock.now().toEpochMilli()) }

    /** Resumes a `PAUSED` schedule, recomputing `nextDueAt` from [now] for cron triggers (D16). */
    override suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean =
        write { database -> SqliteScheduleStore.resume(database, id, now) }

    /** Deletes a schedule row without touching already-started runs (D16). */
    override suspend fun deleteSchedule(id: ScheduleId): Boolean =
        write { database -> SqliteScheduleStore.delete(database, id) }

    /** Atomically claims the next due `ACTIVE` schedule inside a `BEGIN IMMEDIATE` write lock (D16). */
    override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? {
        while (true) {
            val step = write { database -> SqliteScheduleStore.claimOneStep(database, now) }
            when (step) {
                is SqliteScheduleClaimStep.None -> return null
                is SqliteScheduleClaimStep.Skipped -> continue
                is SqliteScheduleClaimStep.Claimed -> return step.claimed
            }
        }
    }

    /** Finalizes [workflowId]'s run-header to `COMPLETED` (issue #216 boundary verdict; upsert — creates it when absent). */
    override suspend fun markWorkflowCompleted(workflowId: WorkflowId) {
        write { database ->
            database.finishScheduledRunRow(workflowId, StepStatus.COMPLETED, clock.now().toEpochMilli())
        }
    }

    /** Finalizes [workflowId]'s run-header to `FAILED` (issue #216 failure verdict; upsert — creates it when absent). */
    override suspend fun markWorkflowFailed(workflowId: WorkflowId) {
        write { database ->
            database.finishScheduledRunRow(workflowId, StepStatus.FAILED, clock.now().toEpochMilli())
        }
    }

    /** Marks the scheduled run's workflow header terminal so `OverlapPolicy.SKIP` unblocks (D16). */
    override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) {
        if (completed) markWorkflowCompleted(workflowId) else markWorkflowFailed(workflowId)
    }

    /** Claims unclaimed historical ticks in `[from, to]` inside `BEGIN IMMEDIATE` (D16). */
    @Suppress("LongParameterList") // overrides ScheduleJournal.backfillSchedule
    override suspend fun backfillSchedule(
        id: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> = write { database ->
        with(SqliteScheduleOps(clock.now().toEpochMilli())) { database.backfill(id, from..to, bounds) }
    }

    /** Atomically claims the next due tick of [id] immediately inside `BEGIN IMMEDIATE` (D16). */
    override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
        write { database ->
            with(SqliteScheduleOps(now.toEpochMilli())) { database.trigger(id, now) }
        }

    /** Persists a `PENDING` signal inside `BEGIN IMMEDIATE`, deduplicating on [idempotencyKey] and rejecting terminal runs (D17). */
    @Suppress("LongParameterList") // overrides SignalJournal.sendSignal
    override suspend fun sendSignal(
        workflowId: WorkflowId,
        signalName: String,
        payload: String?,
        idempotencyKey: String?,
    ): SendSignalResult = write { database ->
        SqliteSignalStore.send(
            database,
            SqliteSendSignalWrite(workflowId, signalName, payload, idempotencyKey, clock.now().toEpochMilli()),
        )
    }

    /** Returns the recorded signal wait for [ref], or `null` if none was registered (D17). */
    override suspend fun lookupSignalWait(ref: SignalWaitRef): SignalWaitRecord? =
        read { database -> SqliteSignalStore.lookupWait(database, ref) }

    /** Atomically resolves, times out, or registers a signal wait inside `BEGIN IMMEDIATE` (D17). */
    @Suppress("LongParameterList") // overrides SignalJournal.resolveOrRegisterWait
    override suspend fun resolveOrRegisterWait(
        ref: SignalWaitRef,
        signalName: String,
        deadline: Instant?,
        now: Instant,
    ): SignalWaitRecord = write { database ->
        SqliteSignalStore.resolveOrRegisterWait(database, SqliteWaitResolutionWrite(ref, signalName, deadline, now))
    }

    /** Read-only wakeup scan returning `WAITING` waits with pending signals or elapsed deadlines (D17). */
    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> =
        read { database -> SqliteSignalStore.pollDueWaits(database, now) }

    /** Lists recorded signals for [workflowId] ordered by `signal_id ASC` (D17). */
    override suspend fun listSignals(workflowId: WorkflowId, signalName: String?): List<SignalRecord> =
        read { database -> SqliteSignalStore.listSignals(database, workflowId, signalName) }

    /** Persists a `PENDING` update with terminal-run rejection, dedup, and `expires_at` bound (D19). */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdate
    override suspend fun sendUpdate(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateResult = write { database ->
        SqliteUpdateStore.send(
            database,
            this,
            SqliteSendUpdateWrite(workflowId, updateName, payload, idempotencyKey, expiresAt, clock.now().toEpochMilli()),
        )
    }

    /**
     * Update-with-start (D24): the terminal check, the `RUNNING`-header claim, and the
     * `PENDING` update insert in one serialized `BEGIN IMMEDIATE` transaction — the
     * started run's carried body is the caller's job (D1), never executed cross-process
     * here.
     */
    @Suppress("LongParameterList") // overrides UpdateJournal.sendUpdateWithStart
    override suspend fun sendUpdateWithStart(
        workflowId: WorkflowId,
        updateName: String,
        payload: String?,
        idempotencyKey: String?,
        expiresAt: Instant?,
    ): SendUpdateWithStartResult = write { database ->
        SqliteUpdateStore.sendWithStart(
            database,
            this,
            SqliteSendUpdateWrite(workflowId, updateName, payload, idempotencyKey, expiresAt, clock.now().toEpochMilli()),
        )
    }

    /** Records the reply onto the resolved wait row, first reply wins (D19). */
    override suspend fun recordUpdateReply(
        workflowId: WorkflowId,
        waitName: String,
        replyPayload: String?,
    ): UpdateReplyStatus = write { database ->
        SqliteUpdateStore.recordReply(
            database,
            SqliteUpdateReplyWrite(workflowId, waitName, replyPayload, clock.now().toEpochMilli()),
        )
    }

    /** Resolves [updateId] through its consumption record to the replying wait row (D19/D20). */
    override suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup =
        read { database -> SqliteUpdateStore.lookupReply(database, updateId) }

    /** Persists a `PENDING` queue item inside `BEGIN IMMEDIATE`, deduplicating on [deduplicationKey] (D18). */
    /** Persists a PENDING queue item, refusing past a declared [maxDepth] (D22, issue #167). */
    override suspend fun enqueue(
        queueName: String,
        payload: String?,
        deduplicationKey: String?,
        priority: Int,
        maxDepth: Long?,
    ): EnqueueResult = write { database ->
        SqliteQueueStore.enqueue(database, queueName, payload, deduplicationKey, priority, maxDepth, clock.now().toEpochMilli())
    }

    /** Atomically claims the next eligible queue item up to [maxConcurrency] inside `BEGIN IMMEDIATE` (D18). */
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
        return write { database ->
            SqliteQueueStore.claimNextItem(
                database,
                queueName,
                maxConcurrency,
                workerId,
                leaseDuration,
                maxLaunchesPerSecond,
                clock.now().toEpochMilli(),
            )
        }
    }

    /** Marks [itemId] `COMPLETED` and releases its concurrency slot (D18). */
    override suspend fun completeItem(itemId: QueueItemId) {
        write { database ->
            with(SqliteQueueStore) { database.finishItem(itemId, QueueItemStatus.COMPLETED, clock.now().toEpochMilli()) }
        }
    }

    /** Marks [itemId] `FAILED` and releases its concurrency slot (D18). */
    override suspend fun failItem(itemId: QueueItemId) {
        write { database ->
            with(SqliteQueueStore) { database.finishItem(itemId, QueueItemStatus.FAILED, clock.now().toEpochMilli()) }
        }
    }

    /** Returns [itemId] to `PENDING` with attempts+1 and a clock-gated re-claim delay (D18, issue #106). */
    override suspend fun retryItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        write { database ->
            with(SqliteQueueStore) { database.retryItem(itemId, retryDelay, clock.now().toEpochMilli()) }
        }
    }

    /**
     * Parks [itemId] to `PENDING` with its attempt budget untouched and a
     * clock-gated re-claim delay (issue #216) — the yield-park twin of
     * [retryItem]; the slot releases immediately.
     */
    override suspend fun parkItem(itemId: QueueItemId, retryDelay: java.time.Duration) {
        require(!retryDelay.isNegative) { "retryDelay must not be negative, got $retryDelay" }
        write { database ->
            with(SqliteQueueStore) { database.parkItem(itemId, retryDelay, clock.now().toEpochMilli()) }
        }
    }

    /** Transitions [itemId] to terminal `DEAD` (D18, issue #106). */
    override suspend fun deadLetterItem(itemId: QueueItemId) {
        write { database ->
            with(SqliteQueueStore) { database.deadLetterItem(itemId, clock.now().toEpochMilli()) }
        }
    }

    /** Returns a terminal `FAILED`/`DEAD` item to `PENDING` at the FIFO tail (issue #122). */
    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult = write { database ->
        with(SqliteQueueStore) { database.requeueItem(itemId, clock.now().toEpochMilli()) }
    }

    /**
     * Pauses claiming in [queueName] — the dispatch gate inside [claimNextItem]
     * (issue #291): the flag write runs in one serialized `BEGIN IMMEDIATE`
     * transaction, the same serialization the claim uses; enqueue stays unbounded.
     */
    override suspend fun pauseQueue(queueName: String): Boolean = write { database ->
        SqliteQueueStore.pauseQueue(database, queueName)
    }

    /** Clears [queueName]'s pause flag so claiming resumes (issue #291). */
    override suspend fun resumeQueue(queueName: String): Boolean = write { database ->
        SqliteQueueStore.resumeQueue(database, queueName)
    }

    /** The persisted pause flag read — an absent control row reads as not paused (issue #291). */
    override suspend fun isQueuePaused(queueName: String): Boolean = read { database ->
        SqliteQueueStore.isPaused(database, queueName)
    }

    /** Bounded per-status item count for gauges and admin listings (issue #122). */
    override suspend fun countQueueItems(queueName: String, status: QueueItemStatus): Long = read { database ->
        SqliteQueueStore.countQueueItems(database, queueName, status)
    }

    /** Returns the persisted queue item for [itemId], or `null` when it does not exist (D18, issue #108). */
    override suspend fun getQueueItem(itemId: QueueItemId): QueueItemRecord? = read { database ->
        SqliteQueueStore.getQueueItem(database, itemId)
    }

    /** Lists persisted queue items in [queueName], with an optional backend-side row cap (D18, issue #136). */
    override suspend fun listQueueItems(
        queueName: String,
        status: QueueItemStatus?,
        limit: Int?,
    ): List<QueueItemRecord> = read { database ->
        SqliteQueueStore.listQueueItems(database, queueName, status, limit)
    }

    /** Returns the number of `PENDING` items in [queueName] (D18). */
    override suspend fun queueDepth(queueName: String): Long = read { database ->
        SqliteQueueStore.queueDepth(database, queueName)
    }

    /**
     * Upserts the latest event row for `(workflowId, eventName)` — latest write
     * wins, `published_at` written by this journal's injected [Clock] (D21; the
     * embedded divergence from PostgresJournal's `now()`), inside one
     * `BEGIN IMMEDIATE` transaction with the committed row read back.
     */
    override suspend fun publishEventRecord(
        workflowId: WorkflowId,
        eventName: String,
        payload: String?,
    ): WorkflowEventRecord = write { database ->
        SqliteEventStore.publish(
            database,
            SqliteEventWrite(workflowId, eventName, payload, clock.now().toEpochMilli()),
        )
    }

    /** One plain read of the latest event row, filtered by the [after] bookmark on the stored instant (D21). */
    override suspend fun pollLatestEvent(
        workflowId: WorkflowId,
        eventName: String,
        after: Instant?,
    ): WorkflowEventRecord? = read { database ->
        SqliteEventStore.pollLatest(database, workflowId, eventName, after)
    }

    /**
     * The cheap retention dry run (design notes, D20). SQLite has no database
     * clock — the documented embedded-backend divergence the
     * [RetentionOps] contract calls out: the cutoff is `now() - retention`
     * on this journal's injected [Clock], never a wall-clock read and never
     * an application-supplied instant.
     */
    override suspend fun countPrunable(retention: java.time.Duration): Int {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        return read { database ->
            SqliteRetentionStore.countPrunable(database, prunableCutoff(retention))
        }
    }

    /**
     * Deletes at most [batchSize] prunable terminal runs, oldest header write
     * first (design notes, D20). Each run is deleted in **its own
     * transaction** — children first, then the header re-checked and deleted
     * only if it is still terminal and still past the cutoff — so a header
     * that stopped being prunable mid-prune rolls that run's transaction back
     * (children restored, zero counts), and a crash mid-prune rolls the
     * current run's transaction back too: the header never goes before its
     * children, so the next prune simply re-selects the run. The cutoff is
     * judged once per call by the journal's injected [Clock] (see
     * [countPrunable]) and the counts are the honest row counts of the
     * executed deletes. Never pruned, at any age: non-terminal headers,
     * `INTENT_RECORDED` side-effect intents, and `suspendo_schedules`.
     */
    override suspend fun prune(retention: java.time.Duration, batchSize: Int): PruneResult {
        require(!retention.isNegative) { "retention must not be negative, got $retention" }
        require(batchSize > 0) { "batchSize must be positive, got $batchSize" }
        val cutoff = prunableCutoff(retention)
        val candidates = read { database ->
            SqliteRetentionStore.selectPrunableCandidates(database, cutoff, batchSize)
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
            // so a rolled-back run (a lost header re-check, or a crash
            // mid-prune) never poisons the honest counts.
            val counts = abortableWrite { database ->
                SqliteRetentionStore.pruneRun(database, workflowId, cutoff)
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
        return PruneResult(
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

    /** Closes the journal's single connection; the journal is unusable afterwards. */
    override fun close() {
        connection.close()
    }

    /**
     * Runs [block] as one read against the journal's connection — no explicit
     * transaction, so reads never take the write lock.
     */
    private suspend fun <T> read(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block(connection) }
    }

    /**
     * Runs [block] as one `BEGIN IMMEDIATE` transaction on the journal's
     * connection: the write lock is held from the transaction's first
     * statement until commit, so no other writer on this database — another
     * journal instance in this process, or another process on the same file —
     * can commit between [block]'s statements. Commits on success; any failure
     * (including cancellation) rolls back first, because the `finally` below
     * restores autocommit mode, which would otherwise commit the remains.
     */
    // TooGenericExceptionCaught: deliberate — a cancelled call arrives as
    // CancellationException (a RuntimeException) and must still roll back.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> write(block: (Connection) -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.autoCommit = false
            try {
                val result = block(connection)
                connection.commit()
                result
            } catch (failure: SQLException) {
                rollbackAndRethrow(connection, failure)
            } catch (failure: RuntimeException) {
                rollbackAndRethrow(connection, failure)
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     * Runs [block] as one `BEGIN IMMEDIATE` transaction whose commit the block
     * itself decides (design notes, D20) — the SQLite analogue of the Postgres
     * journal's abortable transaction: a non-null return commits, a `null`
     * return rolls the transaction back without an exception, restoring the
     * already-deleted children of a run whose header re-check lost. Used by
     * [prune], which must keep that rollback-on-failed-re-check behavior even
     * though SQLite's `BEGIN IMMEDIATE` single-writer rule makes the guard
     * unloseable today — the same statement order as the SQL backends is what
     * keeps the D20 contract verifiable and a future concurrency change from
     * silently dropping it. Deliberately not instantiated with `T = Boolean`:
     * a `false` verdict must stay distinguishable from the abort signal.
     */
    // TooGenericExceptionCaught: deliberate — a cancelled call arrives as
    // CancellationException (a RuntimeException) and must still roll back.
    @Suppress("TooGenericExceptionCaught")
    private suspend fun <T> abortableWrite(block: (Connection) -> T?): T? = withContext(Dispatchers.IO) {
        mutex.withLock {
            connection.autoCommit = false
            try {
                val result = block(connection)
                if (result != null) connection.commit() else connection.rollback()
                result
            } catch (failure: SQLException) {
                rollbackAndRethrow(connection, failure)
            } catch (failure: RuntimeException) {
                rollbackAndRethrow(connection, failure)
            } finally {
                connection.autoCommit = true
            }
        }
    }

    /**
     * Test seam for the shared retention contract (design notes, D20): moves
     * [workflowIds]' stored header write instants back by [olderThan] plus one
     * second, as of this journal's own [Clock] — the SQLite analogue of the
     * Postgres spec aging `updated_at` in SQL, through the journal's own
     * connection and clock.
     */
    internal suspend fun ageWorkflowHeaders(workflowIds: Collection<WorkflowId>, olderThan: java.time.Duration) {
        write { database ->
            val agedTo = clock.now().minus(olderThan).minusSeconds(1).toEpochMilli()
            database.prepareStatement(AGE_WORKFLOW_HEADER_SQL).use { statement ->
                for (workflowId in workflowIds) {
                    statement.setLong(1, agedTo)
                    statement.setString(2, workflowId.value)
                    statement.executeUpdate()
                }
            }
        }
    }

    /**
     * Test seam for the shared run-fence contract (issue #223): bumps
     * [workflowIds]' stored fence by [delta] — the SQLite analogue of one admin
     * write's bump, through the journal's own connection. SQLite carries no
     * [dev.suspendo.core.AdminWriteOps] capability (no leases-refusing admin
     * surface), so the shared contract drives the fence movement through this
     * seam and the engine-side anchor-and-compare is what the contract pins.
     */
    internal suspend fun bumpWorkflowFences(workflowIds: Collection<WorkflowId>, delta: Long = 1) {
        write { database ->
            database.prepareStatement(BUMP_WORKFLOW_FENCE_SQL).use { statement ->
                for (workflowId in workflowIds) {
                    statement.setLong(1, delta)
                    statement.setString(2, workflowId.value)
                    statement.executeUpdate()
                }
            }
        }
    }

    /**
     * Test seam for the shared queue lifecycle contract (issue #242): flips
     * [workflowIds]' stored header back to `RUNNING` and requeues each id's
     * derived originating queue item (the #216 id parse) — the SQLite analogue
     * of `AdminWriteOps.retry`'s two queue halves, header reopen plus the
     * FAILED/DEAD requeue arm (retry reopens the header so the queue claim's
     * terminal-header anti-join admits the run's item again, and the #245
     * dead-lettered parked item re-enters PENDING). SQLite carries no
     * [dev.suspendo.core.AdminWriteOps] capability (no leases-refusing admin
     * surface), so the contract drives the retry through this seam; the fence
     * is untouched, mirroring the testkit seam. The requeue is best-effort: a
     * RUNNING item (the #242 crashed-worker case) is refused and left unchanged.
     */
    internal suspend fun reopenWorkflowHeaders(workflowIds: Collection<WorkflowId>) {
        write { database ->
            val nowMs = clock.now().toEpochMilli()
            for (workflowId in workflowIds) {
                database.prepareStatement(REOPEN_WORKFLOW_HEADER_SQL).use { statement ->
                    statement.setString(1, StepStatus.RUNNING.name)
                    statement.setLong(2, nowMs)
                    statement.setString(3, workflowId.value)
                    statement.executeUpdate()
                }
                queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
                    with(SqliteQueueStore) { database.requeueItem(itemId, nowMs) }
                }
            }
        }
    }

    /**
     * Test seam for the shared queue lifecycle contract (issue #245): the kill
     * analogue — the header-verdict write plus the parked-item derivation (the
     * #216 id parse) and its PENDING-only dead-letter, in one `BEGIN IMMEDIATE`
     * transaction, mirroring what the real `AdminWriteOps.kill` commits on
     * Postgres. SQLite carries no [dev.suspendo.core.AdminWriteOps] capability
     * (no leases-refusing admin surface), so the contract drives the kill
     * through this seam; the fence is untouched, mirroring the testkit seam.
     */
    internal suspend fun killWorkflowRuns(workflowIds: Collection<WorkflowId>) {
        write { database ->
            val nowMs = clock.now().toEpochMilli()
            for (workflowId in workflowIds) {
                database.finishScheduledRunRow(workflowId, StepStatus.FAILED, nowMs)
                queueItemIdFromWorkflowId(workflowId)?.let { itemId ->
                    with(SqliteQueueStore) { database.deadLetterPendingItem(itemId, nowMs) }
                }
            }
        }
    }

    /**
     * Test seam for the shared events contract (design notes, D21): the number of
     * stored rows for `(workflowId, eventName)` — 0 or 1, because the table's
     * primary key **is** the storage key (the testkit's `storedEventRowCount`
     * pattern, read through the journal's own connection).
     */
    internal suspend fun storedEventRowCount(workflowId: WorkflowId, eventName: String): Int = read { database ->
        SqliteEventStore.storedRowCount(database, workflowId, eventName)
    }

    /** The prune cutoff on the injected clock — SQLite has no database clock (D20, "Who judges time"). */
    private fun prunableCutoff(retention: java.time.Duration): Long =
        clock.now().minus(retention).toEpochMilli()

    public companion object {
        /** Default lease lifetime for claimed steps (mirrors PostgresJournal's LeasePolicy default). */
        public val DEFAULT_LEASE_DURATION: Duration = 30.seconds
    }
}

/** Milliseconds a contending writer waits for SQLite's write lock before failing. */
private const val BUSY_TIMEOUT_MS: Int = 5_000

private fun openSqliteConnection(jdbcUrl: String): Connection {
    val config = SQLiteConfig().apply {
        setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
        setBusyTimeout(BUSY_TIMEOUT_MS)
        setJournalMode(SQLiteConfig.JournalMode.WAL)
    }
    return DriverManager.getConnection(jdbcUrl, config.toProperties())
}

/** Internal for the provisioning tests: they replay the schema pass against a failing connection. */
internal fun ensureSqliteSchema(connection: Connection) {
    migrateQueueItemsToFailurePolicy(connection)
    migrateQueueItemsToQueueControls(connection)
    migrateSignalTablesToUpdateReplies(connection)
    migrateWorkflowHeaderToFence(connection)
    migrateStepJournalToSchemaHash(connection)
    val ddl = SqliteJournal::class.java.classLoader.getResourceAsStream(JOURNAL_DDL_RESOURCE)
        ?.use { stream -> stream.readBytes().decodeToString() }
        ?: error("missing classpath resource: $JOURNAL_DDL_RESOURCE")
    ddl.split(';').map(String::trim).filter(String::isNotEmpty).forEach { sql ->
        connection.createStatement().use { statement -> statement.execute(sql) }
    }
}

/**
 * In-place upgrade of the D17 signal tables for updates-with-result (D19, issue #112):
 * pre-V7 databases lack `reply_payload` / `replied_at` on `suspendo_signal_waits` and
 * `expires_at` on `suspendo_signals`. All three columns are nullable, so SQLite's
 * `ALTER TABLE ADD COLUMN` upgrades them in place — no rebuild needed. Fresh databases
 * are created at the final shape by the resource DDL and skip the migration.
 */
private fun migrateSignalTablesToUpdateReplies(connection: Connection) {
    val upgrades = listOf(
        SqliteColumnUpgrade(
            SIGNAL_WAITS_TABLE_NAME,
            UPDATE_REPLY_PAYLOAD_COLUMN,
            "ALTER TABLE $SIGNAL_WAITS_TABLE_NAME ADD COLUMN reply_payload TEXT NULL",
        ),
        SqliteColumnUpgrade(
            SIGNAL_WAITS_TABLE_NAME,
            UPDATE_REPLIED_AT_COLUMN,
            "ALTER TABLE $SIGNAL_WAITS_TABLE_NAME ADD COLUMN replied_at INTEGER NULL",
        ),
        SqliteColumnUpgrade(
            SIGNALS_TABLE_NAME,
            SIGNAL_EXPIRES_AT_COLUMN,
            "ALTER TABLE $SIGNALS_TABLE_NAME ADD COLUMN expires_at INTEGER NULL",
        ),
    )
    for (upgrade in upgrades) {
        val columns = connection.createStatement().use { statement ->
            statement.executeQuery("PRAGMA table_info(${upgrade.table})").use { rows ->
                buildList {
                    while (rows.next()) add(rows.getString("name"))
                }
            }
        }
        if (columns.isEmpty() || upgrade.column in columns) continue
        connection.createStatement().use { statement -> statement.execute(upgrade.ddl) }
    }
}

/** One nullable column the D19 upgrade adds to a pre-V7 table. */
private data class SqliteColumnUpgrade(val table: String, val column: String, val ddl: String)

/**
 * In-place rebuild of `suspendo_queue_items` for journals provisioned before the queue
 * failure policy (D18, issue #106): pre-0.5 tables lack the `attempts` column and the DEAD
 * arm of the status CHECK, and SQLite cannot ALTER either in place. The old table is
 * renamed, rebuilt at the final shape, copied row by row (`attempts = 0`), and dropped;
 * the resource DDL applied right afterwards recreates its indexes and reconciles fresh
 * databases, which are created at the final shape directly and skip the rebuild.
 *
 * The four rebuild statements run as ONE transaction (issue #243 finding 3) — SQLite's
 * DDL is transactional, so a crash mid-provision rolls the whole rebuild back and the
 * next open re-runs it from the intact legacy shape. Committed statement by statement
 * (the pre-#243 behavior), a crash after the rename left no `suspendo_queue_items` at
 * all: the next open's resource DDL silently created a fresh empty table, stranding
 * every legacy row in the renamed table.
 */
private fun migrateQueueItemsToFailurePolicy(connection: Connection) {
    val columns = connection.createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($QUEUE_ITEMS_TABLE_NAME)").use { rows ->
            buildList {
                while (rows.next()) add(rows.getString("name"))
            }
        }
    }
    if (columns.isEmpty() || QUEUE_ATTEMPTS_COLUMN in columns) return
    val legacyTable = "${QUEUE_ITEMS_TABLE_NAME}_pre_failure_policy"
    connection.autoCommit = false
    try {
        connection.createStatement().use { statement ->
            statement.execute("ALTER TABLE $QUEUE_ITEMS_TABLE_NAME RENAME TO $legacyTable")
            statement.execute(QUEUE_ITEMS_FAILURE_POLICY_DDL)
            statement.executeUpdate(
                "INSERT INTO $QUEUE_ITEMS_TABLE_NAME " +
                    "(item_id, queue_name, deduplication_key, workflow_id, payload, status, " +
                    "leased_by, lease_until, enqueued_at, updated_at, attempts) " +
                    "SELECT item_id, queue_name, deduplication_key, workflow_id, payload, status, " +
                    "leased_by, lease_until, enqueued_at, updated_at, 0 " +
                    "FROM $legacyTable",
            )
            statement.execute("DROP TABLE $legacyTable")
        }
        connection.commit()
    } catch (failure: SQLException) {
        rollbackAndRethrow(connection, failure)
    } finally {
        connection.autoCommit = true
    }
}

/**
 * In-place upgrade of `suspendo_queue_items` for the queue controls (D22, issue #167):
 * pre-V10 tables lack `priority` and `claimed_at`. Both are legal in-place
 * `ALTER TABLE ADD COLUMN` adds (`priority`'s constant DEFAULT needs no rebuild since
 * the status CHECK is untouched — the #146/#160 pattern); fresh databases are created
 * at the final shape by the resource DDL and skip the upgrade. On an upgraded file the
 * stale pre-D22 `suspendo_queue_items_pending` index is dropped so the resource DDL
 * applied right afterwards recreates it at the prioritized shape (the V6 drop/recreate
 * precedent).
 */
private fun migrateQueueItemsToQueueControls(connection: Connection) {
    val columns = queueTableColumns(connection)
    if (columns.isEmpty()) return
    val priorityAdded = addQueueColumnIfMissing(
        connection,
        columns,
        QUEUE_PRIORITY_COLUMN,
        "ALTER TABLE $QUEUE_ITEMS_TABLE_NAME ADD COLUMN $QUEUE_PRIORITY_COLUMN INTEGER NOT NULL DEFAULT 0",
    )
    val claimedAtAdded = addQueueColumnIfMissing(
        connection,
        columns,
        QUEUE_CLAIMED_AT_COLUMN,
        "ALTER TABLE $QUEUE_ITEMS_TABLE_NAME ADD COLUMN $QUEUE_CLAIMED_AT_COLUMN INTEGER NULL",
    )
    if (priorityAdded || claimedAtAdded) {
        // the pre-D22 pending index no longer matches the claim order; the resource
        // DDL applied right afterwards recreates it at the prioritized shape
        connection.createStatement().use { statement ->
            statement.execute("DROP INDEX IF EXISTS suspendo_queue_items_pending")
        }
    }
}

/** The `suspendo_queue_items` column names, or an empty list when the table does not exist yet. */
private fun queueTableColumns(connection: Connection): List<String> =
    connection.createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($QUEUE_ITEMS_TABLE_NAME)").use { rows ->
            buildList {
                while (rows.next()) add(rows.getString("name"))
            }
        }
    }

/** Adds one column to `suspendo_queue_items` when absent; returns whether the DDL ran. */
// LongParameterList: the upgrade carries the table's live column list, the guarded column, and its DDL.
@Suppress("LongParameterList")
private fun addQueueColumnIfMissing(
    connection: Connection,
    columns: List<String>,
    column: String,
    ddl: String,
): Boolean {
    if (column in columns) return false
    connection.createStatement().use { statement -> statement.execute(ddl) }
    return true
}

/**
 * In-place upgrade of `suspendo_workflows` for the admin fence (issue #223):
 * pre-#223 tables lack the monotone `fence` column the guarded access anchors
 * and compares — a legal in-place `ALTER TABLE ADD COLUMN` add (constant
 * DEFAULT 0, no rebuild — the D22 precedent). Existing rows take 0: fencing
 * begins at the first admin write after the upgrade (SQLite runs none — no
 * [dev.suspendo.core.AdminWriteOps] capability — so the column stays 0 and
 * every guarded step write compares equal); fresh databases are created at the
 * final shape by the resource DDL and skip the upgrade.
 */
private fun migrateWorkflowHeaderToFence(connection: Connection) {
    val columns = connection.createStatement().use { statement ->
        statement.executeQuery("PRAGMA table_info($WORKFLOW_TABLE_NAME)").use { rows ->
            buildList {
                while (rows.next()) add(rows.getString("name"))
            }
        }
    }
    if (columns.isEmpty() || WORKFLOW_FENCE_COLUMN in columns) return
    connection.createStatement().use { statement ->
        statement.execute("ALTER TABLE $WORKFLOW_TABLE_NAME ADD COLUMN $WORKFLOW_FENCE_COLUMN INTEGER NOT NULL DEFAULT 0")
    }
}

/** Rolls back, rethrows the original failure with any rollback failure attached. */
private fun rollbackAndRethrow(connection: Connection, failure: Exception): Nothing {
    try {
        connection.rollback()
    } catch (rollbackFailure: SQLException) {
        failure.addSuppressed(rollbackFailure)
    }
    throw failure
}
