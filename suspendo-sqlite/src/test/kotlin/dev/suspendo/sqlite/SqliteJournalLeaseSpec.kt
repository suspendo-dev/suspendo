package dev.suspendo.sqlite

import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.sql.DriverManager
import java.time.Instant
import kotlin.time.toJavaDuration

/**
 * The lease a `markRunning` write carries (issue #175): `lease_until` must hold
 * `now + leaseDuration` — a live lease like every `claimNext`-written one — not
 * the bare duration. Driven by a [VirtualClock]; expiry is simulated by shifting
 * the stored `lease_until` in raw SQL (the `TestPostgres.shiftLease` analogue),
 * never by sleeping. Each test leaves its rows terminal (`claimNext` scans the
 * whole table, so non-terminal rows would leak into later tests' scans).
 */
class SqliteJournalLeaseSpec : FunSpec({

    val dir = TestSqlite.newDirectory("lease")
    val jdbcUrl = TestSqlite.fileUrl(dir)
    val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
    val journal = SqliteJournal(jdbcUrl, clock = clock)

    afterSpec {
        journal.close()
        dir.toFile().deleteRecursively()
    }

    fun ref(workflow: String, step: String = "charge") = StepRef(WorkflowId(workflow), step)

    /** Moves [ref]'s stored lease one second into the journal clock's past, as `TestPostgres.shiftLease` does. */
    fun expireLease(ref: StepRef) {
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.prepareStatement(
                "UPDATE $TABLE_NAME SET lease_until = ? WHERE workflow_id = ? AND step_name = ?",
            ).use { statement ->
                statement.setLong(1, clock.now().minusSeconds(1).toEpochMilli())
                statement.setString(2, ref.workflowId.value)
                statement.setString(3, ref.name)
                statement.executeUpdate() shouldBe 1
            }
        }
    }

    test("a markRunning lease is live — claimNext claims nothing while it is unexpired") {
        val r = ref("wf-lease-mark-running")
        journal.markRunning(r)
        journal.claimNext().shouldBeNull() // the engine-written lease holds the step
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("renewLease renews an engine-written lease right after markRunning") {
        val r = ref("wf-lease-renew")
        journal.markRunning(r)
        journal.renewLease(r) shouldBe true
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("once the clock is past a markRunning lease, claimNext adopts the step") {
        val r = ref("wf-lease-adopt")
        journal.markRunning(r)
        expireLease(r)
        val adopted = journal.claimNext().shouldNotBeNull()
        adopted.ref shouldBe r
        adopted.leaseUntil shouldBe clock.now().plus(journal.leaseDuration.toJavaDuration())
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("allowRetry on a side-effect intent is refused while the owning step holds an engine-written lease") {
        val wfId = WorkflowId("wf-lease-side-effect")
        val stepRef = StepRef(wfId, "prepare")
        val seRef = StepRef(wfId, "charge")
        journal.markRunning(stepRef)
        journal.recordIntent(seRef, "lease-spec-key")
        journal.allowRetry(seRef) shouldBe SideEffectResolutionResult.LIVE_LEASE
        journal.lookupSideEffect(seRef)?.status shouldBe SideEffectStatus.INTENT_RECORDED
        // drain
        journal.complete(stepRef, StepOutcome.Completed("done"))
    }
})
