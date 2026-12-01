package dev.suspendo.ktor

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.micrometer.SuspendoMetrics
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import io.micrometer.core.instrument.Tags
import io.micrometer.core.instrument.simple.SimpleMeterRegistry
import kotlinx.coroutines.runBlocking

class SuspendoMetricsBindingSpec : FunSpec({

    fun withApp(configure: SuspendoConfig.() -> Unit, block: suspend TestApplication.() -> Unit) {
        val app = TestApplication { application { install(Suspendo, configure) } }
        try {
            runBlocking { app.block() }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("metrics block is disabled by default and never touches a bare journal") {
        SuspendoConfig().metrics shouldBe null
        withApp({ journal = NoOpJournal }) { start() }
    }

    test("opt-in metrics block binds suspendo.journal.steps gauges with custom tags") {
        val journal = InMemoryJournal()
        val registry = SimpleMeterRegistry()
        withApp({
            this.journal = journal
            metrics {
                this.registry = registry
                tags = Tags.of("journal", "orders")
            }
        }) {
            start()
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            journal.fail(StepRef(WorkflowId("wf-2"), "notify"), StepOutcome.Failed("err", retryable = false))
        }
        registry.meters.shouldHaveSize(StepStatus.entries.size)
        registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
            .tag("journal", "orders").tag(SuspendoMetrics.STATUS_TAG, StepStatus.COMPLETED.name).gauge().value() shouldBe 1.0
        registry.get(SuspendoMetrics.JOURNAL_STATUS_GAUGE)
            .tag("journal", "orders").tag(SuspendoMetrics.STATUS_TAG, StepStatus.FAILED.name).gauge().value() shouldBe 1.0
    }

    test("metrics block without a registry fails fast at startup") {
        shouldThrowExactly<IllegalStateException> {
            withApp({ journal = InMemoryJournal(); metrics { } }) { start() }
        }
    }

    test("metrics block with a journal lacking StepStatusCounts fails fast and registers nothing") {
        val registry = SimpleMeterRegistry()
        shouldThrowExactly<IllegalArgumentException> {
            withApp({ journal = NoOpJournal; metrics { this.registry = registry } }) { start() }
        }
        registry.meters.shouldHaveSize(0)
    }
})
