package dev.suspendo.postgres

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.MissedRunPolicy
import dev.suspendo.core.OverlapPolicy
import dev.suspendo.core.ScheduleClaimDecision
import dev.suspendo.core.ScheduleEvaluator
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleOpsEvaluator
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.scheduleWorkflowId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import javax.sql.DataSource

/** Name of the schedules table created by [SCHEDULES_DDL_RESOURCE] (design notes, D16). */
internal const val SCHEDULE_TABLE_NAME: String = "suspendo_schedules"

private const val SCHEDULE_COLUMNS =
    "schedule_id, trigger_type, cron_expr, one_shot_at, timezone, next_due_at, " +
        "last_fired_at, active_workflow_id, status, overlap_policy, missed_run_policy, catchup_window_ms"

private val SELECT_SCHEDULE = "SELECT $SCHEDULE_COLUMNS FROM $SCHEDULE_TABLE_NAME WHERE schedule_id = ?"
private val SELECT_SCHEDULE_FOR_UPDATE = "$SELECT_SCHEDULE FOR UPDATE"
private val LIST_SCHEDULES = "SELECT $SCHEDULE_COLUMNS FROM $SCHEDULE_TABLE_NAME ORDER BY schedule_id ASC"

private val INSERT_SCHEDULE = """
    INSERT INTO $SCHEDULE_TABLE_NAME (
        schedule_id, trigger_type, cron_expr, one_shot_at, timezone, next_due_at,
        last_fired_at, active_workflow_id, status, overlap_policy, missed_run_policy, catchup_window_ms, updated_at
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now())
    ON CONFLICT (schedule_id) DO NOTHING
""".trimIndent()

private val UPDATE_SCHEDULE_SPEC = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET trigger_type = ?, cron_expr = ?, one_shot_at = ?, timezone = ?, next_due_at = ?,
        status = ?, overlap_policy = ?, missed_run_policy = ?, catchup_window_ms = ?, updated_at = now()
    WHERE schedule_id = ?
""".trimIndent()

private val PAUSE_SCHEDULE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = '${ScheduleStatus.PAUSED.name}', updated_at = now()
    WHERE schedule_id = ? AND status = '${ScheduleStatus.ACTIVE.name}'
""".trimIndent()

private val RESUME_SCHEDULE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = '${ScheduleStatus.ACTIVE.name}', next_due_at = ?, updated_at = now()
    WHERE schedule_id = ? AND status = '${ScheduleStatus.PAUSED.name}'
""".trimIndent()

private val DELETE_SCHEDULE = "DELETE FROM $SCHEDULE_TABLE_NAME WHERE schedule_id = ?"

private val SELECT_DUE_FOR_UPDATE = """
    SELECT $SCHEDULE_COLUMNS
    FROM $SCHEDULE_TABLE_NAME
    WHERE status = '${ScheduleStatus.ACTIVE.name}' AND next_due_at <= ? AND next_due_at <= now()
    ORDER BY next_due_at ASC, schedule_id ASC
    FOR UPDATE SKIP LOCKED
    LIMIT 1
""".trimIndent()

private val SELECT_WORKFLOW_STATUS = "SELECT status FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val INSERT_WORKFLOW_IF_ABSENT = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at)
    VALUES (?, '${StepStatus.RUNNING.name}', now())
    ON CONFLICT (workflow_id) DO NOTHING
""".trimIndent()

private val ADVANCE_SCHEDULE_SKIP = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = ?, next_due_at = ?, updated_at = now()
    WHERE schedule_id = ?
""".trimIndent()

private val ADVANCE_SCHEDULE_FIRE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = ?, next_due_at = ?, last_fired_at = ?, active_workflow_id = ?, updated_at = now()
    WHERE schedule_id = ?
""".trimIndent()

internal sealed interface ScheduleClaimStep {
    data object None : ScheduleClaimStep
    data object Skipped : ScheduleClaimStep
    data class Claimed(val claimed: ClaimedSchedule) : ScheduleClaimStep
}

/** [ScheduleJournal] delegate for [PostgresJournal] (D16). */
@Suppress("TooManyFunctions") // implements the 10-method ScheduleJournal protocol
internal class PostgresScheduleJournal(private val dataSource: DataSource) : ScheduleJournal {

    override suspend fun upsertSchedule(spec: ScheduleSpec, now: Instant): ScheduleRecord =
        transaction(dataSource) { connection -> PostgresScheduleStore.upsert(connection, spec, now) }

    override suspend fun lookupSchedule(id: ScheduleId): ScheduleRecord? = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> PostgresScheduleStore.lookup(connection, id) }
    }

    override suspend fun listSchedules(): List<ScheduleRecord> = withContext(Dispatchers.IO) {
        dataSource.connection.use { connection -> PostgresScheduleStore.list(connection) }
    }

    override suspend fun pauseSchedule(id: ScheduleId): Boolean =
        transaction(dataSource) { connection -> PostgresScheduleStore.pause(connection, id) }

    override suspend fun resumeSchedule(id: ScheduleId, now: Instant): Boolean =
        transaction(dataSource) { connection -> PostgresScheduleStore.resume(connection, id, now) }

    override suspend fun deleteSchedule(id: ScheduleId): Boolean =
        transaction(dataSource) { connection -> PostgresScheduleStore.delete(connection, id) }

    override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? {
        while (true) {
            val step = transaction(dataSource) { connection ->
                PostgresScheduleStore.claimOneStep(connection, now)
            }
            when (step) {
                is ScheduleClaimStep.None -> return null
                is ScheduleClaimStep.Skipped -> continue
                is ScheduleClaimStep.Claimed -> return step.claimed
            }
        }
    }

    override suspend fun finishScheduledRun(workflowId: WorkflowId, completed: Boolean) {
        val status = if (completed) StepStatus.COMPLETED.name else StepStatus.FAILED.name
        transaction(dataSource) { connection -> connection.upsertWorkflowHeaderRow(workflowId, status) }
    }

    @Suppress("LongParameterList") // overrides ScheduleJournal.backfillSchedule
    override suspend fun backfillSchedule(
        id: ScheduleId,
        from: Instant,
        to: Instant,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> = transaction(dataSource) { connection ->
        with(PostgresScheduleOps) { connection.backfill(id, from..to, bounds) }
    }

    override suspend fun triggerSchedule(id: ScheduleId, now: Instant): TriggerScheduleResult =
        transaction(dataSource) { connection ->
            with(PostgresScheduleOps) { connection.trigger(id, now) }
        }
}

internal object PostgresScheduleStore {

    fun lookup(connection: Connection, id: ScheduleId, forUpdate: Boolean = false): ScheduleRecord? =
        connection.prepareStatement(if (forUpdate) SELECT_SCHEDULE_FOR_UPDATE else SELECT_SCHEDULE).use { stmt ->
            stmt.setString(1, id.value)
            stmt.executeQuery().use { rows -> if (rows.next()) ScheduleRowCodec.readRecord(rows) else null }
        }

    fun list(connection: Connection): List<ScheduleRecord> =
        connection.prepareStatement(LIST_SCHEDULES).use { stmt ->
            stmt.executeQuery().use { rows ->
                buildList { while (rows.next()) add(ScheduleRowCodec.readRecord(rows)) }
            }
        }

    fun upsert(connection: Connection, spec: ScheduleSpec, now: Instant): ScheduleRecord {
        val existing = lookup(connection, spec.id, forUpdate = true)
        if (existing == null) {
            val fresh = ScheduleEvaluator.reconcile(null, spec, now)
            if (insertScheduleRow(connection, fresh)) return fresh
            val raced = checkNotNull(lookup(connection, spec.id, forUpdate = true)) {
                "schedule row for ${spec.id} disappeared after conflict"
            }
            return connection.reconcileAndSave(raced, spec, now)
        }
        return connection.reconcileAndSave(existing, spec, now)
    }

    fun pause(connection: Connection, id: ScheduleId): Boolean =
        connection.prepareStatement(PAUSE_SCHEDULE).use { stmt ->
            stmt.setString(1, id.value)
            stmt.executeUpdate() > 0
        }

    fun resume(connection: Connection, id: ScheduleId, now: Instant): Boolean {
        val existing = lookup(connection, id, forUpdate = true) ?: return false
        if (existing.status != ScheduleStatus.PAUSED) return false
        val resumed = ScheduleEvaluator.resume(existing, now)
        return connection.prepareStatement(RESUME_SCHEDULE).use { stmt ->
            ScheduleRowCodec.setNullableInstant(stmt, 1, resumed.nextDueAt)
            stmt.setString(2, id.value)
            stmt.executeUpdate() > 0
        }
    }

    fun delete(connection: Connection, id: ScheduleId): Boolean =
        connection.prepareStatement(DELETE_SCHEDULE).use { stmt ->
            stmt.setString(1, id.value)
            stmt.executeUpdate() > 0
        }

    fun claimOneStep(connection: Connection, now: Instant): ScheduleClaimStep {
        val record = connection.prepareStatement(SELECT_DUE_FOR_UPDATE).use { stmt ->
            stmt.setObject(1, OffsetDateTime.ofInstant(now, ZoneOffset.UTC))
            stmt.executeQuery().use { rows -> if (rows.next()) ScheduleRowCodec.readRecord(rows) else null }
        } ?: return ScheduleClaimStep.None

        val activeRunning = isActiveWorkflowRunning(connection, record)
        return when (val decision = ScheduleEvaluator.evaluateClaim(record, now, activeRunning)) {
            is ScheduleClaimDecision.Skip -> {
                connection.advanceSkip(record.spec.id, decision.nextStatus, decision.nextDueAt)
                ScheduleClaimStep.Skipped
            }
            is ScheduleClaimDecision.Fire -> connection.applyFireDecision(record.spec.id, decision, now)
        }
    }
}

internal object PostgresScheduleOps {

    fun Connection.backfill(
        id: ScheduleId,
        window: ClosedRange<Instant>,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> {
        val record = requireNotNull(PostgresScheduleStore.lookup(this, id)) { "unknown schedule '$id'" }
        val ticks = ScheduleOpsEvaluator.ticksInWindow(record.spec, window.start, window.endInclusive, bounds)
        return buildList {
            prepareStatement(INSERT_WORKFLOW_IF_ABSENT).use { stmt ->
                for (tick in ticks) {
                    val workflowId = scheduleWorkflowId(id, tick)
                    stmt.setString(1, workflowId.value)
                    if (stmt.executeUpdate() == 1) add(ClaimedSchedule(id, workflowId, tick))
                }
            }
        }
    }

    fun Connection.trigger(id: ScheduleId, now: Instant): TriggerScheduleResult {
        val record = PostgresScheduleStore.lookup(this, id, forUpdate = true)
        return when {
            record == null -> TriggerScheduleResult.NotFound
            record.status != ScheduleStatus.ACTIVE -> TriggerScheduleResult.NotActive(record.status)
            isActiveWorkflowRunning(this, record) ->
                TriggerScheduleResult.OverlapSkipped(checkNotNull(record.activeWorkflowId))
            else -> {
                val decision = ScheduleOpsEvaluator.evaluateTrigger(record, now)
                when (val step = applyFireDecision(id, decision, now)) {
                    is ScheduleClaimStep.Claimed -> TriggerScheduleResult.Triggered(step.claimed)
                    is ScheduleClaimStep.Skipped, ScheduleClaimStep.None ->
                        TriggerScheduleResult.AlreadyTriggered(decision.workflowId)
                }
            }
        }
    }
}

internal object ScheduleRowCodec {

    fun readRecord(rows: ResultSet): ScheduleRecord {
        val trigger = parseTrigger(
            triggerType = rows.getString("trigger_type"),
            cronExpr = rows.getString("cron_expr"),
            oneShotAt = rows.getObject("one_shot_at", OffsetDateTime::class.java)?.toInstant(),
        )
        val overlap = parseOverlap(rows.getString("overlap_policy"))
        val catchupMs = (rows.getObject("catchup_window_ms") as Number?)?.toLong()
        val missedRun = parseMissedRun(rows.getString("missed_run_policy"), catchupMs)
        val status = parseStatus(rows.getString("status"))
        val spec = ScheduleSpec(
            id = ScheduleId(rows.getString("schedule_id")),
            trigger = trigger,
            zone = ZoneId.of(rows.getString("timezone")),
            overlap = overlap,
            missedRun = missedRun,
        )
        return ScheduleRecord(
            spec = spec,
            status = status,
            nextDueAt = rows.getObject("next_due_at", OffsetDateTime::class.java)?.toInstant(),
            lastFiredAt = rows.getObject("last_fired_at", OffsetDateTime::class.java)?.toInstant(),
            activeWorkflowId = rows.getString("active_workflow_id")?.let(::WorkflowId),
        )
    }

    fun parseTrigger(triggerType: String?, cronExpr: String?, oneShotAt: Instant?): ScheduleTrigger =
        when (triggerType) {
            "CRON" -> ScheduleTrigger.Cron(
                checkNotNull(cronExpr) { "corrupt schedule row: CRON trigger missing cron_expr" },
            )
            "ONE_SHOT" -> ScheduleTrigger.OneShot(
                checkNotNull(oneShotAt) { "corrupt schedule row: ONE_SHOT trigger missing one_shot_at" },
            )
            else -> error("corrupt schedule row: unknown trigger_type '$triggerType'")
        }

    fun parseStatus(statusName: String?): ScheduleStatus =
        ScheduleStatus.entries.firstOrNull { it.name == statusName }
            ?: error("corrupt schedule row: unknown status '$statusName'")

    fun parseOverlap(raw: String?): OverlapPolicy =
        OverlapPolicy.entries.firstOrNull { it.name == raw }
            ?: error("corrupt schedule row: unknown overlap_policy '$raw'")

    fun parseMissedRun(raw: String?, catchupMs: Long?): MissedRunPolicy = when (raw) {
        "SKIP_MISSED" -> MissedRunPolicy.SkipMissed
        "FIRE_ONCE_LATEST" -> MissedRunPolicy.FireOnceLatest(
            Duration.ofMillis(
                checkNotNull(catchupMs) { "corrupt schedule row: FIRE_ONCE_LATEST missing catchup_window_ms" },
            ),
        )
        else -> error("corrupt schedule row: unknown missed_run_policy '$raw'")
    }

    fun setNullableInstant(stmt: PreparedStatement, index: Int, value: Instant?) {
        if (value != null) {
            stmt.setObject(index, OffsetDateTime.ofInstant(value, ZoneOffset.UTC))
        } else {
            stmt.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE)
        }
    }

    fun setNullableLong(stmt: PreparedStatement, index: Int, value: Long?) {
        if (value != null) stmt.setLong(index, value) else stmt.setNull(index, Types.BIGINT)
    }
}

private fun Connection.reconcileAndSave(
    existing: ScheduleRecord,
    spec: ScheduleSpec,
    now: Instant,
): ScheduleRecord {
    val reconciled = ScheduleEvaluator.reconcile(existing, spec, now)
    if (reconciled != existing) {
        updateScheduleRow(this, reconciled)
    }
    return reconciled
}

private fun insertScheduleRow(connection: Connection, record: ScheduleRecord): Boolean =
    connection.prepareStatement(INSERT_SCHEDULE).use { stmt ->
        val spec = record.spec
        val (triggerType, cronExpr, oneShotAt) = when (val t = spec.trigger) {
            is ScheduleTrigger.Cron -> Triple("CRON", t.expression, null)
            is ScheduleTrigger.OneShot -> Triple("ONE_SHOT", null, t.fireAt)
        }
        val (missedPolicy, catchupMs) = when (val m = spec.missedRun) {
            is MissedRunPolicy.SkipMissed -> "SKIP_MISSED" to null
            is MissedRunPolicy.FireOnceLatest -> "FIRE_ONCE_LATEST" to m.catchupWindow.toMillis()
        }
        stmt.setString(1, spec.id.value)
        stmt.setString(2, triggerType)
        stmt.setString(3, cronExpr)
        ScheduleRowCodec.setNullableInstant(stmt, 4, oneShotAt)
        stmt.setString(5, spec.zone.id)
        ScheduleRowCodec.setNullableInstant(stmt, 6, record.nextDueAt)
        ScheduleRowCodec.setNullableInstant(stmt, 7, record.lastFiredAt)
        stmt.setString(8, record.activeWorkflowId?.value)
        stmt.setString(9, record.status.name)
        stmt.setString(10, spec.overlap.name)
        stmt.setString(11, missedPolicy)
        ScheduleRowCodec.setNullableLong(stmt, 12, catchupMs)
        stmt.executeUpdate() == 1
    }

private fun updateScheduleRow(connection: Connection, record: ScheduleRecord) {
    connection.prepareStatement(UPDATE_SCHEDULE_SPEC).use { stmt ->
        val spec = record.spec
        val (triggerType, cronExpr, oneShotAt) = when (val t = spec.trigger) {
            is ScheduleTrigger.Cron -> Triple("CRON", t.expression, null)
            is ScheduleTrigger.OneShot -> Triple("ONE_SHOT", null, t.fireAt)
        }
        val (missedPolicy, catchupMs) = when (val m = spec.missedRun) {
            is MissedRunPolicy.SkipMissed -> "SKIP_MISSED" to null
            is MissedRunPolicy.FireOnceLatest -> "FIRE_ONCE_LATEST" to m.catchupWindow.toMillis()
        }
        stmt.setString(1, triggerType)
        stmt.setString(2, cronExpr)
        ScheduleRowCodec.setNullableInstant(stmt, 3, oneShotAt)
        stmt.setString(4, spec.zone.id)
        ScheduleRowCodec.setNullableInstant(stmt, 5, record.nextDueAt)
        stmt.setString(6, record.status.name)
        stmt.setString(7, spec.overlap.name)
        stmt.setString(8, missedPolicy)
        ScheduleRowCodec.setNullableLong(stmt, 9, catchupMs)
        stmt.setString(10, spec.id.value)
        stmt.executeUpdate()
    }
}

private fun isActiveWorkflowRunning(connection: Connection, record: ScheduleRecord): Boolean {
    val activeId = record.activeWorkflowId ?: return false
    if (record.spec.overlap != OverlapPolicy.SKIP) return false
    return connection.prepareStatement(SELECT_WORKFLOW_STATUS).use { stmt ->
        stmt.setString(1, activeId.value)
        stmt.executeQuery().use { rows ->
            rows.next() && rows.getString("status") == StepStatus.RUNNING.name
        }
    }
}

private fun Connection.applyFireDecision(
    id: ScheduleId,
    decision: ScheduleClaimDecision.Fire,
    now: Instant,
): ScheduleClaimStep {
    val inserted = prepareStatement(INSERT_WORKFLOW_IF_ABSENT).use { stmt ->
        stmt.setString(1, decision.workflowId.value)
        stmt.executeUpdate() == 1
    }
    if (!inserted) {
        advanceSkip(id, decision.nextStatus, decision.nextDueAt)
        return ScheduleClaimStep.Skipped
    }
    prepareStatement(ADVANCE_SCHEDULE_FIRE).use { stmt ->
        stmt.setString(1, decision.nextStatus.name)
        ScheduleRowCodec.setNullableInstant(stmt, 2, decision.nextDueAt)
        ScheduleRowCodec.setNullableInstant(stmt, 3, now)
        stmt.setString(4, decision.workflowId.value)
        stmt.setString(5, id.value)
        stmt.executeUpdate()
    }
    return ScheduleClaimStep.Claimed(ClaimedSchedule(id, decision.workflowId, decision.scheduledAt))
}

private fun Connection.advanceSkip(id: ScheduleId, status: ScheduleStatus, nextDueAt: Instant?) {
    prepareStatement(ADVANCE_SCHEDULE_SKIP).use { stmt ->
        stmt.setString(1, status.name)
        ScheduleRowCodec.setNullableInstant(stmt, 2, nextDueAt)
        stmt.setString(3, id.value)
        stmt.executeUpdate()
    }
}
