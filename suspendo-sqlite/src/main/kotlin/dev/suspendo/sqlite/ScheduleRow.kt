package dev.suspendo.sqlite

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.ClaimedSchedule
import dev.suspendo.core.MissedRunPolicy
import dev.suspendo.core.OverlapPolicy
import dev.suspendo.core.ScheduleClaimDecision
import dev.suspendo.core.ScheduleEvaluator
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleOpsEvaluator
import dev.suspendo.core.ScheduleRecord
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.scheduleWorkflowId
import java.sql.Connection
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.sql.Types
import java.time.Duration
import java.time.Instant
import java.time.ZoneId

internal const val WORKFLOW_TABLE_NAME: String = "suspendo_workflows"

/** The run header's monotone admin fence (issue #223) — added in place by the open-time upgrade. */
internal const val WORKFLOW_FENCE_COLUMN: String = "fence"
internal const val SCHEDULE_TABLE_NAME: String = "suspendo_schedules"

private const val SCHEDULE_COLUMNS =
    "schedule_id, trigger_type, cron_expr, one_shot_at, timezone, next_due_at, " +
        "last_fired_at, active_workflow_id, status, overlap_policy, missed_run_policy, catchup_window_ms"

private val SELECT_SCHEDULE = "SELECT $SCHEDULE_COLUMNS FROM $SCHEDULE_TABLE_NAME WHERE schedule_id = ?"
private val LIST_SCHEDULES = "SELECT $SCHEDULE_COLUMNS FROM $SCHEDULE_TABLE_NAME ORDER BY schedule_id ASC"

private val INSERT_SCHEDULE = """
    INSERT INTO $SCHEDULE_TABLE_NAME (
        schedule_id, trigger_type, cron_expr, one_shot_at, timezone, next_due_at,
        last_fired_at, active_workflow_id, status, overlap_policy, missed_run_policy, catchup_window_ms, updated_at
    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
""".trimIndent()

private val UPDATE_SCHEDULE_SPEC = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET trigger_type = ?, cron_expr = ?, one_shot_at = ?, timezone = ?, next_due_at = ?,
        status = ?, overlap_policy = ?, missed_run_policy = ?, catchup_window_ms = ?, updated_at = ?
    WHERE schedule_id = ?
""".trimIndent()

private val PAUSE_SCHEDULE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = '${ScheduleStatus.PAUSED.name}', updated_at = ?
    WHERE schedule_id = ? AND status = '${ScheduleStatus.ACTIVE.name}'
""".trimIndent()

private val RESUME_SCHEDULE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = '${ScheduleStatus.ACTIVE.name}', next_due_at = ?, updated_at = ?
    WHERE schedule_id = ? AND status = '${ScheduleStatus.PAUSED.name}'
""".trimIndent()

private val DELETE_SCHEDULE = "DELETE FROM $SCHEDULE_TABLE_NAME WHERE schedule_id = ?"

private val SELECT_DUE = """
    SELECT $SCHEDULE_COLUMNS
    FROM $SCHEDULE_TABLE_NAME
    WHERE status = '${ScheduleStatus.ACTIVE.name}' AND next_due_at <= ?
    ORDER BY next_due_at ASC, schedule_id ASC
    LIMIT 1
""".trimIndent()

private val SELECT_WORKFLOW_STATUS = "SELECT status FROM $WORKFLOW_TABLE_NAME WHERE workflow_id = ?"

private val INSERT_WORKFLOW_IF_ABSENT = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at)
    VALUES (?, '${StepStatus.RUNNING.name}', ?)
    ON CONFLICT (workflow_id) DO NOTHING
""".trimIndent()

private val UPSERT_WORKFLOW_STATUS = """
    INSERT INTO $WORKFLOW_TABLE_NAME (workflow_id, status, updated_at)
    VALUES (?, ?, ?)
    ON CONFLICT (workflow_id) DO UPDATE
    SET status = excluded.status, updated_at = excluded.updated_at
""".trimIndent()

private val ADVANCE_SCHEDULE_SKIP = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = ?, next_due_at = ?, updated_at = ?
    WHERE schedule_id = ?
""".trimIndent()

private val ADVANCE_SCHEDULE_FIRE = """
    UPDATE $SCHEDULE_TABLE_NAME
    SET status = ?, next_due_at = ?, last_fired_at = ?, active_workflow_id = ?, updated_at = ?
    WHERE schedule_id = ?
""".trimIndent()

internal sealed interface SqliteScheduleClaimStep {
    data object None : SqliteScheduleClaimStep
    data object Skipped : SqliteScheduleClaimStep
    data class Claimed(val claimed: ClaimedSchedule) : SqliteScheduleClaimStep
}

internal object SqliteScheduleStore {

    fun lookup(connection: Connection, id: ScheduleId): ScheduleRecord? =
        connection.prepareStatement(SELECT_SCHEDULE).use { stmt ->
            stmt.setString(1, id.value)
            stmt.executeQuery().use { rows -> if (rows.next()) SqliteScheduleCodec.readRecord(rows) else null }
        }

    fun list(connection: Connection): List<ScheduleRecord> =
        connection.prepareStatement(LIST_SCHEDULES).use { stmt ->
            stmt.executeQuery().use { rows ->
                buildList { while (rows.next()) add(SqliteScheduleCodec.readRecord(rows)) }
            }
        }

    fun upsert(connection: Connection, spec: ScheduleSpec, now: Instant): ScheduleRecord {
        val existing = lookup(connection, spec.id)
        val reconciled = ScheduleEvaluator.reconcile(existing, spec, now)
        if (existing == null) {
            insertScheduleRow(connection, reconciled, now.toEpochMilli())
        } else if (reconciled != existing) {
            updateScheduleRow(connection, reconciled, now.toEpochMilli())
        }
        return reconciled
    }

    fun pause(connection: Connection, id: ScheduleId, nowMs: Long): Boolean =
        connection.prepareStatement(PAUSE_SCHEDULE).use { stmt ->
            stmt.setLong(1, nowMs)
            stmt.setString(2, id.value)
            stmt.executeUpdate() > 0
        }

    fun resume(connection: Connection, id: ScheduleId, now: Instant): Boolean {
        val existing = lookup(connection, id) ?: return false
        if (existing.status != ScheduleStatus.PAUSED) return false
        val resumed = ScheduleEvaluator.resume(existing, now)
        return connection.prepareStatement(RESUME_SCHEDULE).use { stmt ->
            SqliteScheduleCodec.setNullableInstant(stmt, 1, resumed.nextDueAt)
            stmt.setLong(2, now.toEpochMilli())
            stmt.setString(3, id.value)
            stmt.executeUpdate() > 0
        }
    }

    fun delete(connection: Connection, id: ScheduleId): Boolean =
        connection.prepareStatement(DELETE_SCHEDULE).use { stmt ->
            stmt.setString(1, id.value)
            stmt.executeUpdate() > 0
        }

    fun claimOneStep(connection: Connection, now: Instant): SqliteScheduleClaimStep {
        val record = connection.prepareStatement(SELECT_DUE).use { stmt ->
            stmt.setLong(1, now.toEpochMilli())
            stmt.executeQuery().use { rows -> if (rows.next()) SqliteScheduleCodec.readRecord(rows) else null }
        } ?: return SqliteScheduleClaimStep.None

        val activeRunning = isActiveWorkflowRunning(connection, record)
        return when (val decision = ScheduleEvaluator.evaluateClaim(record, now, activeRunning)) {
            is ScheduleClaimDecision.Skip -> {
                connection.advanceSkip(record.spec.id, decision, now.toEpochMilli())
                SqliteScheduleClaimStep.Skipped
            }
            is ScheduleClaimDecision.Fire -> connection.applyFireDecision(record.spec.id, decision, now)
        }
    }
}

internal class SqliteScheduleOps(private val nowMs: Long) {

    fun Connection.backfill(
        id: ScheduleId,
        window: ClosedRange<Instant>,
        bounds: BackfillBounds,
    ): List<ClaimedSchedule> {
        val record = requireNotNull(SqliteScheduleStore.lookup(this, id)) { "unknown schedule '$id'" }
        val ticks = ScheduleOpsEvaluator.ticksInWindow(record.spec, window.start, window.endInclusive, bounds)
        return buildList {
            prepareStatement(INSERT_WORKFLOW_IF_ABSENT).use { stmt ->
                for (tick in ticks) {
                    val workflowId = scheduleWorkflowId(id, tick)
                    stmt.setString(1, workflowId.value)
                    stmt.setLong(2, nowMs)
                    if (stmt.executeUpdate() == 1) add(ClaimedSchedule(id, workflowId, tick))
                }
            }
        }
    }

    fun Connection.trigger(id: ScheduleId, now: Instant): TriggerScheduleResult {
        val record = SqliteScheduleStore.lookup(this, id)
        return when {
            record == null -> TriggerScheduleResult.NotFound
            record.status != ScheduleStatus.ACTIVE -> TriggerScheduleResult.NotActive(record.status)
            isActiveWorkflowRunning(this, record) ->
                TriggerScheduleResult.OverlapSkipped(checkNotNull(record.activeWorkflowId))
            else -> {
                val decision = ScheduleOpsEvaluator.evaluateTrigger(record, now)
                when (val step = applyFireDecision(id, decision, now)) {
                    is SqliteScheduleClaimStep.Claimed -> TriggerScheduleResult.Triggered(step.claimed)
                    is SqliteScheduleClaimStep.Skipped, SqliteScheduleClaimStep.None ->
                        TriggerScheduleResult.AlreadyTriggered(decision.workflowId)
                }
            }
        }
    }
}

internal fun Connection.finishScheduledRunRow(workflowId: WorkflowId, status: StepStatus, nowMs: Long) {
    prepareStatement(UPSERT_WORKFLOW_STATUS).use { stmt ->
        stmt.setString(1, workflowId.value)
        stmt.setString(2, status.name)
        stmt.setLong(3, nowMs)
        stmt.executeUpdate()
    }
}

internal object SqliteScheduleCodec {

    fun readRecord(rows: ResultSet): ScheduleRecord {
        val trigger = parseTrigger(
            triggerType = rows.getString("trigger_type"),
            cronExpr = rows.getString("cron_expr"),
            oneShotAt = rows.nullableInstant("one_shot_at"),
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
            nextDueAt = rows.nullableInstant("next_due_at"),
            lastFiredAt = rows.nullableInstant("last_fired_at"),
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
        if (value != null) stmt.setLong(index, value.toEpochMilli()) else stmt.setNull(index, Types.INTEGER)
    }

    fun setNullableLong(stmt: PreparedStatement, index: Int, value: Long?) {
        if (value != null) stmt.setLong(index, value) else stmt.setNull(index, Types.INTEGER)
    }

    private fun ResultSet.nullableInstant(column: String): Instant? =
        (getObject(column) as Number?)?.toLong()?.let(Instant::ofEpochMilli)
}

private fun insertScheduleRow(connection: Connection, record: ScheduleRecord, nowMs: Long) {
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
        SqliteScheduleCodec.setNullableInstant(stmt, 4, oneShotAt)
        stmt.setString(5, spec.zone.id)
        SqliteScheduleCodec.setNullableInstant(stmt, 6, record.nextDueAt)
        SqliteScheduleCodec.setNullableInstant(stmt, 7, record.lastFiredAt)
        stmt.setString(8, record.activeWorkflowId?.value)
        stmt.setString(9, record.status.name)
        stmt.setString(10, spec.overlap.name)
        stmt.setString(11, missedPolicy)
        SqliteScheduleCodec.setNullableLong(stmt, 12, catchupMs)
        stmt.setLong(13, nowMs)
        stmt.executeUpdate()
    }
}

private fun updateScheduleRow(connection: Connection, record: ScheduleRecord, nowMs: Long) {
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
        SqliteScheduleCodec.setNullableInstant(stmt, 3, oneShotAt)
        stmt.setString(4, spec.zone.id)
        SqliteScheduleCodec.setNullableInstant(stmt, 5, record.nextDueAt)
        stmt.setString(6, record.status.name)
        stmt.setString(7, spec.overlap.name)
        stmt.setString(8, missedPolicy)
        SqliteScheduleCodec.setNullableLong(stmt, 9, catchupMs)
        stmt.setLong(10, nowMs)
        stmt.setString(11, spec.id.value)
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
): SqliteScheduleClaimStep {
    val nowMs = now.toEpochMilli()
    val inserted = prepareStatement(INSERT_WORKFLOW_IF_ABSENT).use { stmt ->
        stmt.setString(1, decision.workflowId.value)
        stmt.setLong(2, nowMs)
        stmt.executeUpdate() == 1
    }
    if (!inserted) {
        advanceSkip(id, ScheduleClaimDecision.Skip(decision.nextStatus, decision.nextDueAt), nowMs)
        return SqliteScheduleClaimStep.Skipped
    }
    prepareStatement(ADVANCE_SCHEDULE_FIRE).use { stmt ->
        stmt.setString(1, decision.nextStatus.name)
        SqliteScheduleCodec.setNullableInstant(stmt, 2, decision.nextDueAt)
        stmt.setLong(3, nowMs)
        stmt.setString(4, decision.workflowId.value)
        stmt.setLong(5, nowMs)
        stmt.setString(6, id.value)
        stmt.executeUpdate()
    }
    return SqliteScheduleClaimStep.Claimed(ClaimedSchedule(id, decision.workflowId, decision.scheduledAt))
}

private fun Connection.advanceSkip(id: ScheduleId, decision: ScheduleClaimDecision.Skip, nowMs: Long) {
    prepareStatement(ADVANCE_SCHEDULE_SKIP).use { stmt ->
        stmt.setString(1, decision.nextStatus.name)
        SqliteScheduleCodec.setNullableInstant(stmt, 2, decision.nextDueAt)
        stmt.setLong(3, nowMs)
        stmt.setString(4, id.value)
        stmt.executeUpdate()
    }
}
