package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration

/**
 * Claim/lease semantics (design notes D5) on a file-backed database, driven by
 * a [VirtualClock] — lease expiry is simulated by moving the clock, never by
 * sleeping. Each test leaves its rows terminal (`claimNext` scans the whole
 * table, so non-terminal rows would leak into later tests' scans).
 */
class SqliteJournalClaimSpec : FunSpec({

    val dir = TestSqlite.newDirectory("claim")
    val clock = VirtualClock(Instant.parse("2026-01-01T00:00:00Z"))
    val journal = SqliteJournal(TestSqlite.fileUrl(dir), clock = clock)

    afterSpec {
        journal.close()
        dir.toFile().deleteRecursively()
    }

    fun ref(workflow: String, step: String = "charge") = StepRef(WorkflowId(workflow), step)

    test("claimNext on an empty journal claims nothing") {
        journal.claimNext().shouldBeNull()
    }

    test("a claimed step reports its attempt count, claimant and lease deadline") {
        val r = ref("wf-claim-attempt")
        journal.markRunning(r) // attempt 1
        journal.markRunning(r) // crash + replay counts the next attempt
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable again
        val claimed = journal.claimNext(WorkerId("worker-b"), 100.seconds).shouldNotBeNull()
        claimed.ref shouldBe r
        claimed.attempt shouldBe 2
        claimed.leasedBy shouldBe WorkerId("worker-b")
        claimed.leaseUntil shouldBe clock.now().plus(100.seconds.toJavaDuration())
        // drain: leave the row terminal for later scans
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("claimNext skips COMPLETED rows — terminal work is never adopted") {
        journal.complete(ref("wf-claim-terminal"), StepOutcome.Completed("payload"))
        journal.claimNext().shouldBeNull()
    }

    test("claims come in updated_at order — the stalest work first") {
        val first = ref("wf-claim-order-1")
        val second = ref("wf-claim-order-2")
        journal.markRunning(first)
        clock.advanceBy(5.seconds.toJavaDuration())
        journal.markRunning(second)
        clock.advanceBy(31.seconds.toJavaDuration()) // past both markRunning leases — both adoptable
        journal.claimNext().shouldNotBeNull().workflowId shouldBe first.workflowId
        // drain
        journal.complete(first, StepOutcome.Completed("1"))
        journal.complete(second, StepOutcome.Completed("2"))
    }

    test("an unexpired lease is not re-claimable until the clock passes it") {
        val r = ref("wf-claim-expiry")
        journal.markRunning(r)
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable
        val claimed = journal.claimNext(WorkerId("worker-a")).shouldNotBeNull()
        claimed.leasedBy shouldBe WorkerId("worker-a")
        journal.claimNext(WorkerId("worker-b")).shouldBeNull() // the lease is still active
        clock.advanceBy(31.seconds.toJavaDuration()) // past the 30s default lease — adoptable again
        val adopted = journal.claimNext(WorkerId("worker-c")).shouldNotBeNull()
        adopted.ref shouldBe r
        adopted.leasedBy shouldBe WorkerId("worker-c")
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("renewLease extends only the claimant's own unexpired lease") {
        val r = ref("wf-claim-renew")
        val owner = WorkerId("worker-owner")
        journal.markRunning(r)
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable
        journal.claimNext(owner) // lease_until = t + 61s
        journal.renewLease(r, WorkerId("worker-other")) shouldBe false
        journal.renewLease(r, owner) shouldBe true
        clock.advanceBy(29.seconds.toJavaDuration()) // inside the renewed lease
        journal.renewLease(r, owner) shouldBe true // lease_until moves to t + 90s
        clock.advanceBy(40.seconds.toJavaDuration()) // now t + 100s — past lease_until
        journal.renewLease(r, owner) shouldBe false
        // drain
        journal.complete(r, StepOutcome.Completed("done"))
    }

    test("renewWorkflowLease extends every active lease of the workflow") {
        val workflow = WorkflowId("wf-claim-renew-wf")
        val owner = WorkerId("worker-w")
        journal.markRunning(ref(workflow.value, "a"))
        journal.markRunning(ref(workflow.value, "b"))
        clock.advanceBy(31.seconds.toJavaDuration()) // past both markRunning leases — both adoptable
        journal.claimNext(owner) // a: lease_until = t + 61s
        journal.claimNext(owner) // b: lease_until = t + 61s
        clock.advanceBy(10.seconds.toJavaDuration())
        journal.renewWorkflowLease(workflow, owner) shouldBe true // both rows renewed to t + 71s
        clock.advanceBy(25.seconds.toJavaDuration()) // t + 66s — inside
        journal.renewWorkflowLease(workflow, owner) shouldBe true
        clock.advanceBy(45.seconds.toJavaDuration()) // t + 111s — past the t + 96s renewal
        journal.renewWorkflowLease(workflow, owner) shouldBe false
        journal.renewWorkflowLease(WorkflowId("wf-claim-unknown"), owner) shouldBe false
        // drain
        journal.complete(ref(workflow.value, "a"), StepOutcome.Completed("1"))
        journal.complete(ref(workflow.value, "b"), StepOutcome.Completed("2"))
    }

    test("markRunning clears a failure and counts the next attempt; COMPLETED stays terminal") {
        val r = ref("wf-claim-mr")
        journal.fail(r, StepOutcome.Failed("gateway down", retryable = true, attempt = 1))
        journal.markRunning(r) // failed is not terminal: the failure is cleared
        journal.lookup(r).shouldBeNull() // RUNNING has no outcome yet
        clock.advanceBy(31.seconds.toJavaDuration()) // past the markRunning lease — adoptable
        journal.claimNext().shouldNotBeNull().attempt shouldBe 2
        journal.complete(r, StepOutcome.Completed("ok"))
        journal.markRunning(r) // COMPLETED is terminal — never touched
        journal.lookup(r) shouldBe StepOutcome.Completed("ok")
    }
})
