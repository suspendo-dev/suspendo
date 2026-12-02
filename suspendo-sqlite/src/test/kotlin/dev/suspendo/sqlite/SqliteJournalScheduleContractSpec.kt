package dev.suspendo.sqlite

import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.scheduleWorkflowId
import dev.suspendo.test.AbstractScheduleJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.time.Instant

/**
 * Shared [AbstractScheduleJournalContract] (D16) against [SqliteJournal],
 * plus unit-level corrupt-row guards and a two-connection file-backed
 * concurrency race proving `BEGIN IMMEDIATE` delivers exactly-once per tick.
 */
class SqliteJournalScheduleContractSpec : AbstractScheduleJournalContract({
    SqliteJournal("jdbc:sqlite::memory:")
}) {
    init {
        test("SqliteScheduleCodec rejects corrupt trigger, status, overlap, and missed-run values loudly") {
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseTrigger("BOGUS", null, null) }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseTrigger("CRON", null, null) }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseTrigger("ONE_SHOT", null, null) }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseStatus("BOGUS") }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseOverlap("BOGUS") }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseMissedRun("BOGUS", null) }
            shouldThrow<IllegalStateException> { SqliteScheduleCodec.parseMissedRun("FIRE_ONCE_LATEST", null) }
        }

        test("two SqliteJournal connections racing claimDueSchedule on one file claim exactly once") {
            val dbFile = Files.createTempFile("suspendo-sched-race-", ".db")
            val url = "jdbc:sqlite:${dbFile.toAbsolutePath()}"
            val base = Instant.parse("2026-01-01T00:00:00Z")
            val tick = Instant.parse("2026-01-01T01:00:00Z")
            val id = ScheduleId("sqlite-race")
            val first = SqliteJournal(url, workerId = WorkerId("sqlite-a"))
            val second = SqliteJournal(url, workerId = WorkerId("sqlite-b"))
            try {
                first.upsertSchedule(ScheduleSpec(id, ScheduleTrigger.Cron("0 * * * *")), base)
                val gate = CompletableDeferred<Unit>()
                val claims = coroutineScope {
                    val a = async { gate.await(); first.claimDueSchedule(tick) }
                    val b = async { gate.await(); second.claimDueSchedule(tick) }
                    gate.complete(Unit)
                    awaitAll(a, b)
                }
                val winners = claims.filterNotNull()
                winners.size shouldBe 1
                winners.single().workflowId shouldBe scheduleWorkflowId(id, tick)
            } finally {
                first.close()
                second.close()
                Files.deleteIfExists(dbFile)
            }
        }
    }
}
