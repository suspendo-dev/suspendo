package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/** Pure-JVM unit tests for lease value types and policy validation (no Docker required). */
class LeasePolicySpec : FunSpec({

    test("WorkerId rejects blank ids and generates distinct random ids") {
        shouldThrow<IllegalArgumentException> { WorkerId("   ") }
        val first = WorkerId.random()
        first.value.isNotBlank() shouldBe true
        first shouldNotBe WorkerId.random()
    }

    test("LeasePolicy validates positive durations and heartbeat < leaseDuration") {
        val defaults = LeasePolicy()
        (defaults.heartbeatInterval < defaults.leaseDuration) shouldBe true
        shouldThrow<IllegalArgumentException> { LeasePolicy(leaseDuration = 0.seconds) }
        shouldThrow<IllegalArgumentException> { LeasePolicy(leaseDuration = 10.seconds, heartbeatInterval = 10.seconds) }
        shouldThrow<IllegalArgumentException> {
            LeasePolicy(leaseDuration = 10.seconds, heartbeatInterval = 3.seconds, adoptionInterval = 0.seconds)
        }
    }

    test("a zero leaseDuration fails the positivity check, not the ordering check") {
        // the explicit positive heartbeat/adoption isolate the lease clause: a boundary-flipped
        // positivity check would let the constructor through to the ordering failure instead
        val error = shouldThrow<IllegalArgumentException> {
            LeasePolicy(leaseDuration = 0.seconds, heartbeatInterval = 1.seconds, adoptionInterval = 1.seconds)
        }
        error.message!!.contains("at least 1ms") shouldBe true
    }

    test("a zero heartbeatInterval fails the positivity check") {
        shouldThrow<IllegalArgumentException> {
            LeasePolicy(leaseDuration = 1.seconds, heartbeatInterval = 0.seconds, adoptionInterval = 1.seconds)
        }
    }

    test("WorkerId renders as its value — it names leases, listings, and error messages") {
        WorkerId("worker-7").toString() shouldBe "worker-7"
        "${WorkerId("worker-8")}" shouldBe "worker-8"
        listOf(WorkerId("worker-9")).toString() shouldBe "[worker-9]"
    }

    test("ClaimedRun.ref matches workflowId and stepName") {
        val claimed = ClaimedRun(WorkflowId("wf-1"), "charge", 1, WorkerId("worker-a"), Instant.EPOCH)
        claimed.ref shouldBe StepRef(WorkflowId("wf-1"), "charge")
    }
})
