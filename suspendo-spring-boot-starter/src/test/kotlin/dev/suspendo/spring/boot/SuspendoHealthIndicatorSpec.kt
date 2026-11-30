package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.spring.SuspendoHealth
import dev.suspendo.spring.SuspendoLifecycle
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import org.springframework.boot.actuate.health.Status
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner

private val UP_COUNTS: Map<StepStatus, Int> = mapOf(StepStatus.COMPLETED to 3)

/** Journal answering the [StepStatusCounts] liveness read with fixed counts. */
private class HealthyJournal : FakeJournal(), StepStatusCounts {
    override suspend fun statusCounts(): Map<StepStatus, Int> = UP_COUNTS
}

/** Journal whose liveness read fails — the "database down" health case. */
private class UnreachableJournal : FakeJournal(), StepStatusCounts {
    override suspend fun statusCounts(): Map<StepStatus, Int> = error("journal down")
}

class SuspendoHealthIndicatorSpec : FunSpec({

    // typed Supplier via the (String, Class, Supplier) overload — a bare
    // withBean(Class, Supplier { ... }) can resolve to the vararg
    // constructorArgs overload and silently drop the supplier (slice-1 lesson)
    val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(SuspendoAutoConfiguration::class.java))
    val journal: Supplier<Journal> = Supplier { HealthyJournal() }

    test("Journal bean present — health beans installed, indicator UP with details") {
        runner.withBean("journal", Journal::class.java, journal).run { context ->
            context.containsBean("suspendoHealth") shouldBe true
            context.containsBean("suspendoHealthIndicator") shouldBe true

            val health = context.getBean(SuspendoHealthIndicator::class.java).health()
            health.status shouldBe Status.UP
            health.details[SuspendoHealth.WORKERS] shouldBe "running"
            health.details[SuspendoHealth.JOURNAL] shouldBe "reachable"
            health.details[SuspendoHealth.STEP_COUNTS] shouldBe UP_COUNTS.toString()
        }
    }

    test("journal read failing — indicator DOWN with the failure detail") {
        val unreachable: Supplier<Journal> = Supplier { UnreachableJournal() }
        runner.withBean("journal", Journal::class.java, unreachable).run { context ->
            val health = context.getBean(SuspendoHealthIndicator::class.java).health()
            health.status shouldBe Status.DOWN
            health.details[SuspendoHealth.WORKERS] shouldBe "running"
            health.details[SuspendoHealth.JOURNAL] shouldBe "unreachable: journal down"
        }
    }

    test("journal without the liveness capability — indicator DOWN with the reason") {
        runner.withBean("journal", Journal::class.java, Supplier { FakeJournal() }).run { context ->
            val health = context.getBean(SuspendoHealthIndicator::class.java).health()
            health.status shouldBe Status.DOWN
            health.details[SuspendoHealth.JOURNAL] shouldBe
                "journal does not implement StepStatusCounts — no liveness read"
        }
    }

    test("lifecycle stopped — indicator DOWN with the workers detail") {
        runner.withBean("journal", Journal::class.java, journal).run { context ->
            context.getBean(SuspendoLifecycle::class.java).stop()

            val health = context.getBean(SuspendoHealthIndicator::class.java).health()
            health.status shouldBe Status.DOWN
            health.details shouldBe mapOf(SuspendoHealth.WORKERS to "stopped")
        }
    }

    test("an explicit SuspendoHealth bean wins over the autoconfigured one") {
        // reports stopped regardless of the real lifecycle — proves the
        // indicator consults the user's bean, not the autoconfigured one
        val stopped: Supplier<SuspendoHealth> =
            Supplier { SuspendoHealth(HealthyJournal(), isRunning = { false }) }
        runner
            .withBean("journal", Journal::class.java, journal)
            .withBean("suspendoHealth", SuspendoHealth::class.java, stopped)
            .run { context ->
                context.getBean(SuspendoLifecycle::class.java).isRunning() shouldBe true
                context.getBean(SuspendoHealthIndicator::class.java).health().status shouldBe Status.DOWN
            }
    }
})
