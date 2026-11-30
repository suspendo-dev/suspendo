package dev.suspendo.spring

import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import java.util.concurrent.atomic.AtomicInteger

private val UP_COUNTS: Map<StepStatus, Int> =
    mapOf(StepStatus.RUNNING to 1, StepStatus.COMPLETED to 2)

/** Journal answering the [StepStatusCounts] liveness read with fixed counts. */
private class HealthyJournal : FakeJournal(), StepStatusCounts {

    /** Number of liveness reads served; lets specs observe when the journal is touched. */
    val reads = AtomicInteger()

    override suspend fun statusCounts(): Map<StepStatus, Int> {
        reads.incrementAndGet()
        return UP_COUNTS
    }
}

/** Journal whose liveness read fails with [failure]. */
private class FailingJournal(private val failure: Exception) : FakeJournal(), StepStatusCounts {
    override suspend fun statusCounts(): Map<StepStatus, Int> = throw failure
}

class SuspendoHealthSpec : FunSpec({

    test("up — workers running and the journal answers the liveness read") {
        val journal = HealthyJournal()
        val health = SuspendoHealth(journal, isRunning = { true })

        health.check() shouldBe SuspendoHealth.State(
            up = true,
            details = mapOf(
                SuspendoHealth.WORKERS to "running",
                SuspendoHealth.JOURNAL to "reachable",
                SuspendoHealth.STEP_COUNTS to UP_COUNTS.toString(),
            ),
        )
        journal.reads.get() shouldBe 1
    }

    test("down — workers stopped, the journal is not touched") {
        val journal = HealthyJournal()
        val health = SuspendoHealth(journal, isRunning = { false })

        health.check() shouldBe SuspendoHealth.State(
            up = false,
            details = mapOf(SuspendoHealth.WORKERS to "stopped"),
        )
        journal.reads.get() shouldBe 0
    }

    test("down — journal read fails, the failure message is the detail") {
        val health = SuspendoHealth(FailingJournal(IllegalStateException("connection refused")), isRunning = { true })

        health.check() shouldBe SuspendoHealth.State(
            up = false,
            details = mapOf(
                SuspendoHealth.WORKERS to "running",
                SuspendoHealth.JOURNAL to "unreachable: connection refused",
            ),
        )
    }

    test("down — journal without the StepStatusCounts capability") {
        val health = SuspendoHealth(FakeJournal(), isRunning = { true })

        health.check() shouldBe SuspendoHealth.State(
            up = false,
            details = mapOf(
                SuspendoHealth.WORKERS to "running",
                SuspendoHealth.JOURNAL to "journal does not implement StepStatusCounts — no liveness read",
            ),
        )
    }

    test("cancellation propagates instead of turning into DOWN") {
        val health = SuspendoHealth(FailingJournal(CancellationException("probe cancelled")), isRunning = { true })

        shouldThrow<CancellationException> { health.check() }.message shouldBe "probe cancelled"
    }
})
