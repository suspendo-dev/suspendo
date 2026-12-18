package dev.suspendo.ktor

import dev.suspendo.core.SchemaMismatchEvent
import dev.suspendo.core.SchemaMismatchPolicy
import dev.suspendo.core.StepCompletedEvent
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
// alias: the same-package `Suspendo` below is the Ktor plugin this spec installs
import dev.suspendo.core.Suspendo as SuspendoEngine
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.Serializable

@Serializable
private data class Receipt(val id: String, val total: Int)

/**
 * The `workflow { ... }` knob (design notes D10 v2; issue #269): the plugin
 * runs no workflow invocations of its own, so it exposes the configured
 * policy and mismatch hook back through [SuspendoWorkflowKey] for the host's
 * own `Suspendo.workflow(...)` call sites — pinned here end to end.
 */
class SuspendoWorkflowConfigSpec : FunSpec({

    fun withApp(configure: SuspendoConfig.() -> Unit, block: suspend TestApplication.() -> Unit) {
        val app = TestApplication { application { install(Suspendo, configure) } }
        try {
            runBlocking { app.block() }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("workflow block is disabled by default; the attribute still exposes the engine defaults") {
        SuspendoConfig().workflow shouldBe null
        withApp({ journal = NoOpJournal }) {
            start()
            val workflow = application.attributes[SuspendoWorkflowKey]
            workflow.schemaMismatchPolicy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE
        }
    }

    test("workflow block configures the policy the host reads back from the attribute") {
        withApp({
            journal = NoOpJournal
            workflow { schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST }
        }) {
            start()
            application.attributes[SuspendoWorkflowKey]
                .schemaMismatchPolicy shouldBe SchemaMismatchPolicy.FAIL_FAST
        }
    }

    test("the exposed policy and hook drive a replay mismatch end to end") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-ktor-mm")
        val events = mutableListOf<SchemaMismatchEvent>()
        withApp({
            this.journal = journal
            workflow {
                schemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE
                onSchemaMismatch = { events.add(it) }
            }
        }) {
            start()
            SuspendoEngine.workflow(wf, journal) {
                step<Receipt>("receipt", version = 1) { Receipt("old", 1) }
            }
            // the host's call site, wired exactly as the attribute documents
            val workflow = application.attributes[SuspendoWorkflowKey]
            SuspendoEngine.workflow(
                wf, journal,
                schemaMismatchPolicy = workflow.schemaMismatchPolicy,
                onSchemaMismatch = workflow.onSchemaMismatch,
            ) {
                step<Receipt>("receipt", version = 2) { Receipt("new", 2) }
            }
        }
        events.shouldHaveSize(1)
        events[0].workflowId shouldBe wf
        events[0].stepName shouldBe "receipt"
        events[0].policy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE
    }

    test("the completion hook reaches a first-run step and stays silent on replay (issue #288)") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-ktor-step-completed")
        val events = mutableListOf<StepCompletedEvent>()
        withApp({
            this.journal = journal
            workflow { onStepCompleted = { events.add(it) } }
        }) {
            start()
            // the host's call site, wired exactly as the attribute documents
            val workflow = application.attributes[SuspendoWorkflowKey]
            SuspendoEngine.workflow(wf, journal, onStepCompleted = workflow.onStepCompleted) {
                step<Receipt>("receipt") { Receipt("x", 1) }
            }
            SuspendoEngine.workflow(wf, journal, onStepCompleted = workflow.onStepCompleted) {
                step<Receipt>("receipt") { Receipt("y", 2) } // replay: the body never runs, no event
            }
        }
        events.shouldHaveSize(1)
        events[0].workflowId shouldBe wf
        events[0].stepName shouldBe "receipt"
        events[0].attempt shouldBe 1
    }

    test("repeat calls reconfigure the same WorkflowConfig") {
        val config = SuspendoConfig()
        config.workflow { schemaMismatchPolicy = SchemaMismatchPolicy.IGNORE }
        val first = requireNotNull(config.workflow)
        config.workflow { schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST }
        config.workflow shouldBe first // same instance reconfigured, not replaced
        first.schemaMismatchPolicy shouldBe SchemaMismatchPolicy.FAIL_FAST
    }
})
