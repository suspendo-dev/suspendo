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

    test("ClaimedRun.ref matches workflowId and stepName") {
        val claimed = ClaimedRun(WorkflowId("wf-1"), "charge", 1, WorkerId("worker-a"), Instant.EPOCH)
        claimed.ref shouldBe StepRef(WorkflowId("wf-1"), "charge")
    }
})
