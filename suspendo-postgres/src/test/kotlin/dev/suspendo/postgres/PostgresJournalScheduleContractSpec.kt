package dev.suspendo.postgres

import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleStatus
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.Suspendo
import dev.suspendo.core.scheduleWorkflowId
import dev.suspendo.test.AbstractScheduleJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Instant
import java.util.UUID

/**
 * Shared [AbstractScheduleJournalContract] (D16) against real Postgres (Testcontainers)
 * plus Postgres-specific invariants: multi-worker `FOR UPDATE SKIP LOCKED` exactly-once
 * firing race, D5 database-clock gate (`next_due_at <= now()`), `markWorkflowCompleted`
 * unblocking `OverlapPolicy.SKIP`, and unit-level corrupt-row mapping guards.
 */
class PostgresJournalScheduleContractSpec : AbstractScheduleJournalContract({
    if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null
}) {
    init {
        test("ScheduleRowCodec rejects corrupt trigger, status, overlap, and missed-run values loudly") {
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseTrigger("BOGUS", null, null) }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseTrigger("CRON", null, null) }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseTrigger("ONE_SHOT", null, null) }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseStatus("BOGUS") }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseOverlap("BOGUS") }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseMissedRun("BOGUS", null) }
            shouldThrow<IllegalStateException> { ScheduleRowCodec.parseMissedRun("FIRE_ONCE_LATEST", null) }
        }

        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("concurrent claimDueSchedule across 8 competing Postgres workers fires exactly once per tick") {
                val id = ScheduleId("pg-sched-race-${UUID.randomUUID()}")
                val base = Instant.parse("2026-01-01T00:00:00Z")
                val tick = Instant.parse("2026-01-01T01:00:00Z")
                try {
                    Suspendo.applySchedules(journal, listOf(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *"))))
                    // Pin next_due_at to a past tick so all 8 workers race for the exact same firing
                    journal.deleteSchedule(id)
                    journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)

                    val workers = List(8) { idx ->
                        PostgresJournal(TestPostgres.dataSource, workerId = WorkerId("sched-worker-$idx"))
                    }
                    val gate = CompletableDeferred<Unit>()
                    val claims = coroutineScope {
                        val deferred = workers.map { worker ->
                            async {
                                gate.await()
                                worker.claimDueSchedule(tick.plusSeconds(5))
                            }
                        }
                        gate.complete(Unit)
                        deferred.awaitAll()
                    }

                    val winners = claims.filterNotNull()
                    winners.size shouldBe 1
                    winners.single().scheduleId shouldBe id
                    winners.single().scheduledAt shouldBe tick
                    winners.single().workflowId shouldBe scheduleWorkflowId(id, tick)
                    TestPostgres.storedWorkflow(winners.single().workflowId).status shouldBe "RUNNING"
                } finally {
                    journal.deleteSchedule(id)
                }
            }

            test("DB-clock gate: a worker ahead of Postgres now() cannot claim a future schedule early") {
                val id = ScheduleId("pg-sched-clock-${UUID.randomUUID()}")
                val base = Instant.parse("2026-01-01T00:00:00Z")
                try {
                    journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                    TestPostgres.shiftScheduleDue(id, 3600) // next_due_at = now() + 1h in Postgres

                    val farFuture = Instant.now().plusSeconds(86_400)
                    journal.claimDueSchedule(farFuture).shouldBeNull()
                    journal.lookupSchedule(id)?.status shouldBe ScheduleStatus.ACTIVE
                } finally {
                    journal.deleteSchedule(id)
                }
            }

            test("PostgresJournal.markWorkflowCompleted unblocks OverlapPolicy.SKIP for the next tick") {
                val id = ScheduleId("pg-sched-overlap-${UUID.randomUUID()}")
                val base = Instant.parse("2026-01-01T00:00:00Z")
                try {
                    journal.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                    val first = journal.claimDueSchedule(Instant.parse("2026-01-01T01:00:00Z")).shouldNotBeNull()

                    // 02:00 skipped while first run header is RUNNING
                    journal.claimDueSchedule(Instant.parse("2026-01-01T02:00:00Z")).shouldBeNull()

                    // Finalize header via PostgresJournal.markWorkflowCompleted (same path PostgresWorker uses)
                    journal.markWorkflowCompleted(first.workflowId)
                    val third = journal.claimDueSchedule(Instant.parse("2026-01-01T03:00:00Z")).shouldNotBeNull()
                    third.scheduledAt shouldBe Instant.parse("2026-01-01T03:00:00Z")
                } finally {
                    journal.deleteSchedule(id)
                }
            }
        }
    }
}
