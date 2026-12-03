package dev.suspendo.test

import dev.suspendo.core.BackfillBounds
import dev.suspendo.core.MissedRunPolicy
import dev.suspendo.core.OverlapPolicy
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleJournal
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.TriggerScheduleResult
import dev.suspendo.core.scheduleWorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/**
 * The canonical scheduled-workflows journal contract (design notes, D16) as a
 * shared Kotest base: every [ScheduleJournal] backend (`InMemoryJournal`,
 * `PostgresJournal`, `SqliteJournal`) must satisfy these cases.
 *
 * The factory may return `null` when the backend is unavailable (e.g. no Docker
 * daemon for Postgres specs) — no cases register then. Every case uses unique
 * schedule ids and cleans up its rows so shared-database backends stay isolated.
 */
public abstract class AbstractScheduleJournalContract(
    newJournal: () -> ScheduleJournal?,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        val base = Instant.parse("2026-01-01T00:00:00Z")

        fun newId(tag: String): ScheduleId = ScheduleId("sched-$tag-${UUID.randomUUID()}")

        test("unknown schedule lookups and lifecycle writes return null/false") {
            val id = newId("missing")
            journal.lookupSchedule(id).shouldBeNull()
            journal.pauseSchedule(id) shouldBe false
            journal.resumeSchedule(id, base) shouldBe false
            journal.deleteSchedule(id) shouldBe false
        }

        test("upsertSchedule reconciles new, unchanged, and changed specs cleanly") {
            val id = newId("reconcile")
            try {
                val hourly = ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))
                val created = journal.upsertSchedule(hourly, base)
                created.status shouldBe ScheduleStatus.ACTIVE
                created.nextDueAt shouldBe Instant.parse("2026-01-01T01:00:00Z")

                // pause and re-apply identical spec: paused status and nextDueAt are preserved
                journal.pauseSchedule(id) shouldBe true
                val unchanged = journal.upsertSchedule(hourly, base.plusSeconds(1800))
                unchanged.status shouldBe ScheduleStatus.PAUSED
                unchanged.nextDueAt shouldBe Instant.parse("2026-01-01T01:00:00Z")

                // change policy only: preserves nextDueAt and PAUSED status
                val policyOnly = hourly.copy(overlap = OverlapPolicy.ALLOW)
                val afterPolicy = journal.upsertSchedule(policyOnly, base.plusSeconds(1800))
                afterPolicy.spec.overlap shouldBe OverlapPolicy.ALLOW
                afterPolicy.status shouldBe ScheduleStatus.PAUSED
                afterPolicy.nextDueAt shouldBe Instant.parse("2026-01-01T01:00:00Z")

                // change trigger: recomputes nextDueAt while preserving PAUSED status
                val changed = policyOnly.copy(
                    trigger = ScheduleTrigger.Cron("30 2 * * *"),
                    zone = ZoneId.of("America/New_York"),
                    missedRun = MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(15)),
                )
                val updated = journal.upsertSchedule(changed, base)
                updated.spec shouldBe changed
                updated.status shouldBe ScheduleStatus.PAUSED
                updated.nextDueAt shouldBe Instant.parse("2026-01-01T07:30:00Z")
                journal.lookupSchedule(id) shouldBe updated
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("listSchedules returns persisted schedules ordered by id ascending") {
            val prefix = "sched-list-${UUID.randomUUID()}"
            val idB = ScheduleId("$prefix-b")
            val idA = ScheduleId("$prefix-a")
            try {
                journal.upsertSchedule(ScheduleSpec(idB, ScheduleTrigger.OneShot(base.plusSeconds(60))), base)
                journal.upsertSchedule(ScheduleSpec(idA, ScheduleTrigger.OneShot(base.plusSeconds(120))), base)
                val listed = journal.listSchedules().filter { it.spec.id.value.startsWith(prefix) }
                listed.map { it.spec.id } shouldBe listOf(idA, idB)
            } finally {
                journal.deleteSchedule(idA)
                journal.deleteSchedule(idB)
            }
        }

        test("claimDueSchedule fires cron tick with deterministic workflowId and advances nextDueAt") {
            val id = newId("cron-fire")
            try {
                val spec = ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))
                journal.upsertSchedule(spec, base)

                journal.claimDueSchedule(Instant.parse("2026-01-01T00:59:59Z")).shouldBeNull()

                val tickAt = Instant.parse("2026-01-01T01:00:00Z")
                val claimed = journal.claimDueSchedule(tickAt.plusSeconds(5)).shouldNotBeNull()
                claimed.scheduleId shouldBe id
                claimed.scheduledAt shouldBe tickAt
                claimed.workflowId shouldBe scheduleWorkflowId(id, tickAt)

                val stored = journal.lookupSchedule(id).shouldNotBeNull()
                stored.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")
                stored.activeWorkflowId shouldBe claimed.workflowId
                stored.lastFiredAt shouldBe tickAt.plusSeconds(5)
                journal.claimDueSchedule(tickAt.plusSeconds(10)).shouldBeNull()
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("OneShot fires once and transitions to COMPLETED") {
            val id = newId("oneshot")
            val fireAt = base.plusSeconds(600)
            try {
                journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.OneShot(fireAt)), base)
                journal.claimDueSchedule(fireAt.minusSeconds(1)).shouldBeNull()

                val claimed = journal.claimDueSchedule(fireAt).shouldNotBeNull()
                claimed.workflowId shouldBe scheduleWorkflowId(id, fireAt)

                val stored = journal.lookupSchedule(id).shouldNotBeNull()
                stored.status shouldBe ScheduleStatus.COMPLETED
                stored.nextDueAt.shouldBeNull()
                journal.claimDueSchedule(fireAt.plusSeconds(60)).shouldBeNull()
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("overlap SKIP blocks while active run is RUNNING and resumes after finishScheduledRun") {
            val id = newId("overlap-skip")
            try {
                journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                val first = journal.claimDueSchedule(Instant.parse("2026-01-01T01:00:00Z")).shouldNotBeNull()

                // still RUNNING at 02:00 -> tick skipped and nextDueAt advances to 03:00
                journal.claimDueSchedule(Instant.parse("2026-01-01T02:00:00Z")).shouldBeNull()
                val afterSkip = journal.lookupSchedule(id).shouldNotBeNull()
                afterSkip.nextDueAt shouldBe Instant.parse("2026-01-01T03:00:00Z")
                afterSkip.activeWorkflowId shouldBe first.workflowId

                // finish run -> 03:00 fires normally
                journal.finishScheduledRun(first.workflowId, completed = true)
                val third = journal.claimDueSchedule(Instant.parse("2026-01-01T03:00:00Z")).shouldNotBeNull()
                third.scheduledAt shouldBe Instant.parse("2026-01-01T03:00:00Z")
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("overlap ALLOW fires subsequent ticks while prior run is still RUNNING") {
            val id = newId("overlap-allow")
            try {
                val spec = ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"), overlap = OverlapPolicy.ALLOW)
                journal.upsertSchedule(spec, base)
                val first = journal.claimDueSchedule(Instant.parse("2026-01-01T01:00:00Z")).shouldNotBeNull()
                val second = journal.claimDueSchedule(Instant.parse("2026-01-01T02:00:00Z")).shouldNotBeNull()

                first.scheduledAt shouldBe Instant.parse("2026-01-01T01:00:00Z")
                second.scheduledAt shouldBe Instant.parse("2026-01-01T02:00:00Z")
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("missed-run policies: SkipMissed skips outage ticks; FireOnceLatest fires latest within window") {
            val skipId = newId("missed-skip")
            val catchupId = newId("missed-catchup")
            try {
                journal.upsertSchedule(
                    ScheduleSpec(skipId, ScheduleTrigger.Cron("0 * * * *"), missedRun = MissedRunPolicy.SkipMissed),
                    base,
                )
                journal.upsertSchedule(
                    ScheduleSpec(
                        catchupId,
                        ScheduleTrigger.Cron("0 * * * *"),
                        missedRun = MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(30)),
                    ),
                    base,
                )

                // jump to 04:20 (missed 01:00, 02:00, 03:00, 04:00)
                val afterOutage = Instant.parse("2026-01-01T04:20:00Z")
                val claimed = journal.claimDueSchedule(afterOutage).shouldNotBeNull()
                claimed.scheduleId shouldBe catchupId
                claimed.scheduledAt shouldBe Instant.parse("2026-01-01T04:00:00Z")
                journal.claimDueSchedule(afterOutage).shouldBeNull()

                journal.lookupSchedule(skipId)?.nextDueAt shouldBe Instant.parse("2026-01-01T05:00:00Z")
                journal.lookupSchedule(catchupId)?.nextDueAt shouldBe Instant.parse("2026-01-01T05:00:00Z")
            } finally {
                journal.deleteSchedule(skipId)
                journal.deleteSchedule(catchupId)
            }
        }

        test("pause stops future ticks, resume recomputes nextDueAt, and delete removes the row") {
            val id = newId("lifecycle")
            try {
                journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                journal.pauseSchedule(id) shouldBe true
                journal.pauseSchedule(id) shouldBe false
                journal.claimDueSchedule(Instant.parse("2026-01-01T02:00:00Z")).shouldBeNull()

                journal.resumeSchedule(id, Instant.parse("2026-01-01T02:15:00Z")) shouldBe true
                journal.resumeSchedule(id, Instant.parse("2026-01-01T02:15:00Z")) shouldBe false
                journal.lookupSchedule(id)?.nextDueAt shouldBe Instant.parse("2026-01-01T03:00:00Z")

                journal.deleteSchedule(id) shouldBe true
                journal.lookupSchedule(id).shouldBeNull()
                journal.claimDueSchedule(Instant.parse("2026-01-01T04:00:00Z")).shouldBeNull()
            } finally {
                journal.deleteSchedule(id)
            }
        }

        test("backfillSchedule claims bounded ticks, deduplicates existing runs, and fails fast on bounds") {
            val id = newId("backfill")
            val oneShotId = newId("backfill-oneshot")
            val h1 = Instant.parse("2026-01-01T01:00:00Z")
            val h2 = Instant.parse("2026-01-01T02:00:00Z")
            val h3 = Instant.parse("2026-01-01T03:00:00Z")
            val h4 = Instant.parse("2026-01-01T04:00:00Z")
            try {
                journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                // Pre-fire 01:00 via normal claim and finish it
                val normal = journal.claimDueSchedule(h1).shouldNotBeNull()
                journal.finishScheduledRun(normal.workflowId, completed = true)
                val beforeCursor = journal.lookupSchedule(id).shouldNotBeNull().nextDueAt

                // Pause schedule: backfill still works and never mutates status or nextDueAt
                journal.pauseSchedule(id) shouldBe true
                val first = journal.backfillSchedule(id, h1, h3)
                first.map { it.scheduledAt } shouldContainExactly listOf(h2, h3)
                first.map { it.workflowId } shouldContainExactly listOf(scheduleWorkflowId(id, h2), scheduleWorkflowId(id, h3))
                journal.lookupSchedule(id)?.status shouldBe ScheduleStatus.PAUSED
                journal.lookupSchedule(id)?.nextDueAt shouldBe beforeCursor

                // Overlapping window [02:00, 04:00] deduplicates 02:00 and 03:00, claiming only 04:00
                journal.backfillSchedule(id, h2, h4).map { it.scheduledAt } shouldContainExactly listOf(h4)
                journal.backfillSchedule(id, h1, h4) shouldBe emptyList()

                // OneShot inside vs outside window + dedup
                val shotAt = base.plusSeconds(900)
                journal.upsertSchedule(ScheduleSpec(oneShotId, ScheduleTrigger.OneShot(shotAt)), base)
                journal.backfillSchedule(oneShotId, base, shotAt.minusSeconds(1)) shouldBe emptyList()
                journal.backfillSchedule(oneShotId, base, shotAt).map { it.scheduledAt } shouldContainExactly listOf(shotAt)
                journal.backfillSchedule(oneShotId, base, shotAt) shouldBe emptyList()

                // Fail-fast guards: unknown id, inverted window, maxWindow, maxTicks (zero side effects!)
                shouldThrow<IllegalArgumentException> { journal.backfillSchedule(newId("missing"), h1, h2) }
                shouldThrow<IllegalArgumentException> { journal.backfillSchedule(id, h3, h1) }
                shouldThrow<IllegalArgumentException> {
                    journal.backfillSchedule(id, h1, h4, BackfillBounds(maxWindow = Duration.ofHours(1)))
                }
                val h5 = Instant.parse("2026-01-01T05:00:00Z")
                val h7 = Instant.parse("2026-01-01T07:00:00Z")
                shouldThrow<IllegalArgumentException> {
                    journal.backfillSchedule(id, h5, h7, BackfillBounds(maxTicks = 2))
                }
                // Nothing was written by the rejected call: all 3 ticks remain unclaimed
                journal.backfillSchedule(id, h5, h7, BackfillBounds(maxTicks = 3)).size shouldBe 3
            } finally {
                journal.deleteSchedule(id)
                journal.deleteSchedule(oneShotId)
            }
        }

        test("triggerSchedule claims next due tick immediately, enforces overlap SKIP/ALLOW, and handles edge states") {
            val skipId = newId("trigger-skip")
            val allowId = newId("trigger-allow")
            val shotId = newId("trigger-oneshot")
            val early = Instant.parse("2026-01-01T00:15:00Z")
            try {
                journal.triggerSchedule(newId("missing"), early) shouldBe TriggerScheduleResult.NotFound

                journal.upsertSchedule(ScheduleSpec(skipId, ScheduleTrigger.Cron("0 * * * *")), base)
                val first = journal.triggerSchedule(skipId, early)
                    .shouldBeInstanceOf<TriggerScheduleResult.Triggered>().claimed
                first.scheduledAt shouldBe Instant.parse("2026-01-01T01:00:00Z")
                first.workflowId shouldBe scheduleWorkflowId(skipId, Instant.parse("2026-01-01T01:00:00Z"))
                journal.lookupSchedule(skipId)?.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")

                // Active run still RUNNING -> OverlapSkipped without advancing nextDueAt
                val skipped = journal.triggerSchedule(skipId, early.plusSeconds(60))
                    .shouldBeInstanceOf<TriggerScheduleResult.OverlapSkipped>()
                skipped.activeWorkflowId shouldBe first.workflowId
                journal.lookupSchedule(skipId)?.nextDueAt shouldBe Instant.parse("2026-01-01T02:00:00Z")

                // Finish run; pre-backfill 02:00 -> AlreadyTriggered advances cursor to 03:00
                journal.finishScheduledRun(first.workflowId, completed = true)
                journal.backfillSchedule(skipId, Instant.parse("2026-01-01T02:00:00Z"), Instant.parse("2026-01-01T02:00:00Z"))
                val dup = journal.triggerSchedule(skipId, early.plusSeconds(120))
                    .shouldBeInstanceOf<TriggerScheduleResult.AlreadyTriggered>()
                dup.workflowId shouldBe scheduleWorkflowId(skipId, Instant.parse("2026-01-01T02:00:00Z"))
                journal.lookupSchedule(skipId)?.nextDueAt shouldBe Instant.parse("2026-01-01T03:00:00Z")

                // Paused schedule -> NotActive(PAUSED)
                journal.pauseSchedule(skipId) shouldBe true
                journal.triggerSchedule(skipId, early) shouldBe TriggerScheduleResult.NotActive(ScheduleStatus.PAUSED)

                // Overlap ALLOW triggers concurrently
                journal.upsertSchedule(
                    ScheduleSpec(allowId, ScheduleTrigger.Cron("0 * * * *"), overlap = OverlapPolicy.ALLOW),
                    base,
                )
                val a1 = journal.triggerSchedule(allowId, early).shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
                val a2 = journal.triggerSchedule(allowId, early).shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
                a1.claimed.scheduledAt shouldBe Instant.parse("2026-01-01T01:00:00Z")
                a2.claimed.scheduledAt shouldBe Instant.parse("2026-01-01T02:00:00Z")

                // OneShot triggers early, completes, then rejects repeat trigger as NotActive(COMPLETED)
                val fireAt = base.plusSeconds(3600)
                journal.upsertSchedule(ScheduleSpec(shotId, ScheduleTrigger.OneShot(fireAt)), base)
                journal.triggerSchedule(shotId, early).shouldBeInstanceOf<TriggerScheduleResult.Triggered>()
                journal.lookupSchedule(shotId)?.status shouldBe ScheduleStatus.COMPLETED
                journal.triggerSchedule(shotId, early) shouldBe TriggerScheduleResult.NotActive(ScheduleStatus.COMPLETED)
            } finally {
                journal.deleteSchedule(skipId)
                journal.deleteSchedule(allowId)
                journal.deleteSchedule(shotId)
            }
        }
    }
})
