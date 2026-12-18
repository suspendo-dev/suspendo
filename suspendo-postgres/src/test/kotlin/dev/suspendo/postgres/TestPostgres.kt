package dev.suspendo.postgres

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRef
import dev.suspendo.core.WorkflowId
import org.testcontainers.DockerClientFactory
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.sql.Connection
import java.sql.DriverManager
import java.time.OffsetDateTime

/** One journal row as physically stored; assertions bypass the journal API with it. */
internal data class StoredRow(
    val status: String,
    val attempt: Int,
    val payload: String?,
    val errorMessage: String?,
    val retryable: Boolean?,
    val updatedAt: OffsetDateTime?,
    val leasedBy: String?,
    val leaseUntil: OffsetDateTime?,
)

/** One timer row as physically stored; assertions bypass the journal API with it. */
internal data class StoredTimer(
    val dueAt: OffsetDateTime?,
    val status: String,
)

/** One workflow run-header row as physically stored; assertions bypass the journal API with it. */
internal data class StoredWorkflow(
    val status: String,
    val updatedAt: OffsetDateTime?,
    val fence: Long,
)

/**
 * Testcontainers Postgres shared by every integration spec in this module,
 * plus the assertion helpers that bypass the journal API. The container and
 * pool are lazy: nothing starts unless a Docker daemon is present, and the
 * pool's daemon threads die with the test JVM.
 */
internal object TestPostgres {

    /**
     * True when a usable Docker daemon is present; specs register no tests
     * otherwise. When `SUSPENDO_REQUIRE_DOCKER=true` and no daemon is present,
     * reading this property throws instead of returning `false` (issue #187):
     * the specs check it at registration time, so the failure surfaces as a
     * spec-initialization error and the test task fails — a required-Docker
     * build must never pass silently on a skipped Postgres suite.
     */
    val available: Boolean by lazy {
        val dockerAvailable = DockerClientFactory.instance().isDockerAvailable()
        if (!dockerAvailable && System.getenv("SUSPENDO_REQUIRE_DOCKER") == "true") {
            error("SUSPENDO_REQUIRE_DOCKER is set but Docker is unavailable: the Postgres specs cannot run")
        }
        dockerAvailable
    }

    private val container: PostgreSQLContainer<Nothing> by lazy {
        PostgreSQLContainer<Nothing>(DockerImageName.parse("postgres:18-alpine")).apply {
            withDatabaseName("suspendo")
            withUsername("suspendo")
            withPassword("suspendo")
            // validates the real V1..V13 DDL resources shipped in main sources
            withInitScripts(
                JOURNAL_DDL_RESOURCE,
                SIDE_EFFECT_JOURNAL_DDL_RESOURCE,
                SCHEDULES_DDL_RESOURCE,
                SIGNALS_DDL_RESOURCE,
                QUEUES_DDL_RESOURCE,
                QUEUE_FAILURE_POLICY_DDL_RESOURCE,
                UPDATE_REPLIES_DDL_RESOURCE,
                RETENTION_DDL_RESOURCE,
                EVENTS_DDL_RESOURCE,
                QUEUE_CONTROLS_DDL_RESOURCE,
                RUN_FENCE_DDL_RESOURCE,
                SCHEMA_HASH_DDL_RESOURCE,
                QUEUE_PAUSE_DDL_RESOURCE,
            )
            start()
        }
    }

    /** Pooled DataSource wired the way a host app would wire it in production. */
    val dataSource: HikariDataSource by lazy {
        val config = HikariConfig().apply {
            jdbcUrl = container.jdbcUrl
            username = container.username
            password = container.password
            maximumPoolSize = POOL_SIZE
            poolName = "suspendo-integration"
        }
        HikariDataSource(config)
    }

    /** Opens a raw connection for assertions that must bypass the journal API. */
    internal fun <T> withConnection(block: (Connection) -> T): T =
        DriverManager.getConnection(container.jdbcUrl, container.username, container.password).use(block)

    /** Clears every row from the journal and run-header tables for tests that scan globally via claimNext. */
    internal fun truncate(): Unit = withConnection { connection ->
        connection.createStatement().use {
            it.execute("TRUNCATE TABLE $TABLE_NAME")
            it.execute("TRUNCATE TABLE $WORKFLOW_TABLE_NAME")
        }
    }

    /**
     * Clears every row from every journal table — the retention specs assert
     * global counts ([dev.suspendo.core.RetentionOps.countPrunable] has no
     * workflow filter), so no leftover run from another spec may count.
     */
    internal fun truncateAll(): Unit = withConnection { connection ->
        connection.createStatement().use {
            it.execute("TRUNCATE TABLE $TABLE_NAME, $WORKFLOW_TABLE_NAME, $TIMER_TABLE_NAME")
            it.execute("TRUNCATE TABLE $SIDE_EFFECT_TABLE_NAME, $SIGNALS_TABLE_NAME, $SIGNAL_WAITS_TABLE_NAME")
            it.execute("TRUNCATE TABLE $QUEUE_ITEMS_TABLE_NAME, $SCHEDULE_TABLE_NAME, $WORKFLOW_EVENTS_TABLE_NAME")
        }
    }

    /** The number of event rows stored for `(workflowId, eventName)` — proves "exactly one" (D21). */
    internal fun eventRowCount(workflowId: WorkflowId, eventName: String): Int = withConnection { connection ->
        connection.prepareStatement(
            "SELECT count(*) AS row_count FROM $WORKFLOW_EVENTS_TABLE_NAME " +
                "WHERE workflow_id = ? AND event_name = ?",
        ).use { statement ->
            statement.setString(1, workflowId.value)
            statement.setString(2, eventName)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "count query returned no row" }
                rows.getInt("row_count")
            }
        }
    }

    /** The journal row for [ref], read straight from the table. */
    internal fun storedRow(ref: StepRef): StoredRow = withConnection { connection ->
        connection.prepareStatement(
            "SELECT status, attempt, payload, error_message, retryable, updated_at, leased_by, lease_until " +
                "FROM $TABLE_NAME WHERE workflow_id = ? AND step_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no journal row for $ref" }
                StoredRow(
                    status = rows.getString("status"),
                    attempt = rows.getInt("attempt"),
                    payload = rows.getString("payload"),
                    errorMessage = rows.getString("error_message"),
                    retryable = rows.getObject("retryable") as Boolean?,
                    updatedAt = rows.getObject("updated_at", OffsetDateTime::class.java),
                    leasedBy = rows.getString("leased_by"),
                    leaseUntil = rows.getObject("lease_until", OffsetDateTime::class.java),
                )
            }
        }
    }

    /** Rows recorded for [ref] — proves "exactly one" at the storage level. */
    internal fun journalRowCount(ref: StepRef): Int = withConnection { connection ->
        connection.prepareStatement(
            "SELECT count(*) AS row_count FROM $TABLE_NAME WHERE workflow_id = ? AND step_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "count query returned no row" }
                rows.getInt("row_count")
            }
        }
    }

    /** The run-header row for [workflowId], read straight from the table (issue #60). */
    internal fun storedWorkflow(workflowId: WorkflowId): StoredWorkflow = withConnection { connection ->
        connection.prepareStatement(
            "SELECT status, updated_at, fence FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?",
        ).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no run-header row for $workflowId" }
                StoredWorkflow(
                    status = rows.getString("status"),
                    fence = rows.getLong("fence"),
                    updatedAt = rows.getObject("updated_at", OffsetDateTime::class.java),
                )
            }
        }
    }

    /** The run-header row for [workflowId], or `null` when the run has been pruned (D20). */
    internal fun findWorkflow(workflowId: WorkflowId): StoredWorkflow? = withConnection { connection ->
        connection.prepareStatement(
            "SELECT status, updated_at, fence FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?",
        ).use { statement ->
            statement.setString(1, workflowId.value)
            statement.executeQuery().use { rows ->
                if (rows.next()) {
                    StoredWorkflow(
                        status = rows.getString("status"),
                    fence = rows.getLong("fence"),
                        updatedAt = rows.getObject("updated_at", OffsetDateTime::class.java),
                    )
                } else {
                    null
                }
            }
        }
    }

    /**
     * Ages [workflowIds]' header writes to `now() - [olderThan] - 1s` **inside
     * Postgres** — the retention contract's aging seam: the cutoff is judged by
     * the database clock only, so aging must happen in database time too.
     */
    internal fun ageWorkflowHeaders(workflowIds: Collection<WorkflowId>, olderThan: java.time.Duration) {
        if (workflowIds.isEmpty()) return
        withConnection { connection ->
            connection.prepareStatement(
                "UPDATE $WORKFLOW_TABLE_NAME " +
                    "SET updated_at = now() - (? * interval '1 millisecond') - interval '1 second' " +
                    "WHERE workflow_id = ANY (?)",
            ).use { statement ->
                statement.setLong(1, olderThan.toMillis())
                statement.setArray(
                    2,
                    connection.createArrayOf("text", workflowIds.map { it.value }.toTypedArray()),
                )
                statement.executeUpdate()
            }
        }
    }

    /** Moves [workflowId]'s header `updated_at` to `now() + [offsetSeconds]` inside Postgres (negative ages it). */
    internal fun shiftWorkflowUpdatedAt(workflowId: WorkflowId, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $WORKFLOW_TABLE_NAME SET updated_at = now() + (? * interval '1 second') WHERE workflow_id = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setString(2, workflowId.value)
            check(statement.executeUpdate() == 1) { "expected one run-header row for $workflowId when shifting updated_at" }
        }
    }

    /** The retention index names the V8 DDL must have created (D20 — exactly two). */
    internal fun retentionIndexNames(): Set<String> = withConnection { connection ->
        connection.prepareStatement(
            "SELECT indexname FROM pg_indexes WHERE indexname IN (?, ?)",
        ).use { statement ->
            statement.setString(1, "suspendo_workflows_prunable")
            statement.setString(2, "suspendo_signals_workflow")
            statement.executeQuery().use { rows ->
                buildSet {
                    while (rows.next()) add(rows.getString("indexname"))
                }
            }
        }
    }

    /** Seconds between the row's updated_at (written by now()) and the database's current now(). */
    internal fun secondsSinceLastUpdate(ref: StepRef): Double = withConnection { connection ->
        connection.prepareStatement(
            "SELECT extract(epoch FROM (now() - updated_at)) AS age " +
                "FROM $TABLE_NAME WHERE workflow_id = ? AND step_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no journal row for $ref" }
                rows.getDouble("age")
            }
        }
    }

    /**
     * Moves [ref]'s `lease_until` to `now() + offsetSeconds` inside Postgres so
     * tests simulate expiry (negative offset) or near-expiry without sleeping.
     */
    internal fun shiftLease(ref: StepRef, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $TABLE_NAME SET lease_until = now() + (? * interval '1 second') " +
                "WHERE workflow_id = ? AND step_name = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setString(2, ref.workflowId.value)
            statement.setString(3, ref.name)
            check(statement.executeUpdate() == 1) { "expected one row for $ref when shifting lease" }
        }
    }

    /** Seconds remaining until `lease_until` in Postgres DB time, or `null` when unleased. */
    internal fun leaseRemainingSeconds(ref: StepRef): Double? = withConnection { connection ->
        connection.prepareStatement(
            "SELECT extract(epoch FROM (lease_until - now())) AS remaining " +
                "FROM $TABLE_NAME WHERE workflow_id = ? AND step_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no journal row for $ref" }
                (rows.getObject("remaining") as Number?)?.toDouble()
            }
        }
    }

    /** The timer row for [ref], read straight from the timer table. */
    internal fun storedTimer(ref: TimerRef): StoredTimer = withConnection { connection ->
        connection.prepareStatement(
            "SELECT due_at, status FROM $TIMER_TABLE_NAME WHERE workflow_id = ? AND timer_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "no timer row for $ref" }
                StoredTimer(
                    dueAt = rows.getObject("due_at", OffsetDateTime::class.java),
                    status = rows.getString("status"),
                )
            }
        }
    }

    /** Rows recorded for [ref] — proves "exactly one" at the storage level. */
    internal fun timerRowCount(ref: TimerRef): Int = withConnection { connection ->
        connection.prepareStatement(
            "SELECT count(*) AS row_count FROM $TIMER_TABLE_NAME WHERE workflow_id = ? AND timer_name = ?",
        ).use { statement ->
            statement.setString(1, ref.workflowId.value)
            statement.setString(2, ref.name)
            statement.executeQuery().use { rows ->
                check(rows.next()) { "count query returned no row" }
                rows.getInt("row_count")
            }
        }
    }

    /**
     * Moves [ref]'s `due_at` to `now() + offsetSeconds` inside Postgres so
     * tests open and close the delivery gate on the database clock — the
     * due-time boundary is exercised via SQL-side timestamps, never sleeps
     * and never application-wall-time arithmetic.
     */
    internal fun shiftTimerDue(ref: TimerRef, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $TIMER_TABLE_NAME SET due_at = now() + (? * interval '1 second') " +
                "WHERE workflow_id = ? AND timer_name = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setString(2, ref.workflowId.value)
            statement.setString(3, ref.name)
            check(statement.executeUpdate() == 1) { "expected one row for $ref when shifting due_at" }
        }
    }

    /** Moves [id]'s `next_due_at` to `now() + offsetSeconds` inside Postgres to test the DB-clock gate. */
    internal fun shiftScheduleDue(id: ScheduleId, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $SCHEDULE_TABLE_NAME SET next_due_at = now() + (? * interval '1 second') WHERE schedule_id = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setString(2, id.value)
            check(statement.executeUpdate() == 1) { "expected one row for $id when shifting next_due_at" }
        }
    }

    /** Moves [ref]'s signal wait `deadline` to `now() + offsetSeconds` inside Postgres to test the DB-clock gate. */
    internal fun shiftSignalWaitDeadline(ref: SignalWaitRef, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $SIGNAL_WAITS_TABLE_NAME SET deadline = now() + (? * interval '1 second') " +
                "WHERE workflow_id = ? AND wait_name = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setString(2, ref.workflowId.value)
            statement.setString(3, ref.waitName)
            check(statement.executeUpdate() == 1) { "expected one row for $ref when shifting deadline" }
        }
    }

    /** Moves an update row's `expires_at` to `now() + offsetSeconds` inside Postgres to test the DB-clock gate (D19). */
    internal fun shiftUpdateExpiry(updateId: Long, offsetSeconds: Long): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $SIGNALS_TABLE_NAME SET expires_at = now() + (? * interval '1 second') WHERE signal_id = ?",
        ).use { statement ->
            statement.setLong(1, offsetSeconds)
            statement.setLong(2, updateId)
            check(statement.executeUpdate() == 1) { "expected one row for update $updateId when shifting expires_at" }
        }
    }

    /**
     * Ages every queue row's `lease_until` and `claimed_at` by [duration] **inside
     * Postgres** — the queue contracts' `advanceTime` seam (issue #186): the queue
     * store judges retry-delay gates, lease expiries and the dispatch-rate trailing
     * window with `now()`, so advancing time must happen in database time too,
     * never as a real sleep. NULL-safe: a row without a lease or claim keeps its
     * NULLs, and relative offsets between rows survive the aging intact.
     */
    internal fun ageQueueClocks(duration: java.time.Duration): Unit = withConnection { connection ->
        connection.prepareStatement(
            "UPDATE $QUEUE_ITEMS_TABLE_NAME " +
                "SET lease_until = lease_until - (? * interval '1 millisecond'), " +
                "claimed_at = claimed_at - (? * interval '1 millisecond')",
        ).use { statement ->
            statement.setLong(1, duration.toMillis())
            statement.setLong(2, duration.toMillis())
            statement.executeUpdate()
        }
    }

    private const val POOL_SIZE = 16
}
