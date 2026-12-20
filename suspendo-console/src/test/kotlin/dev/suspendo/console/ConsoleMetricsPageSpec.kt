package dev.suspendo.console

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunSummary
import dev.suspendo.core.ScheduleId
import dev.suspendo.core.ScheduleSpec
import dev.suspendo.core.ScheduleTrigger
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import java.time.Instant

/** The fixture queue names — the registered spec domain the panel reads. */
private const val ORDERS = "orders"
private const val EMAILS = "emails"

/** The fixture spec domain — one spec with items, one always empty. */
private val ordersSpec = QueueSpec<String>(name = ORDERS, maxConcurrency = 4) { }
private val emailsSpec = QueueSpec<String>(name = EMAILS, maxConcurrency = 4) { }

/** A console app whose journal is [journal], spec domain the fixture pair, metrics endpoint [metricsPath]. */
private fun metricsApp(journal: Journal, metricsPath: String? = null): TestApplication = TestApplication {
    application {
        install(SuspendoConsole) {
            this.journal = journal
            queueSpecs += ordersSpec
            queueSpecs += emailsSpec
            metricsPath?.let { this.metricsPath = it }
        }
    }
}

/** Serves [block] against a running console bound to [journal], stopping it after. */
private fun serve(journal: Journal, metricsPath: String? = null, block: suspend (TestApplication) -> Unit) {
    val app = metricsApp(journal, metricsPath)
    try {
        runBlocking { app.start(); block(app) }
    } finally {
        runBlocking { app.stop() }
    }
}

/**
 * Seeds the observable state every capability-read panel item reads: two
 * COMPLETED step rows and one FAILED (the in-memory journal records no
 * RUNNING step rows — RUNNING is lease state), two unknown-outcome
 * side-effect intents, pending and dead queue items, one paused schedule
 * beside one active, and two open waits on the one run that carries a step
 * row (so `RunListing` lists it).
 */
private suspend fun seedMetricsState(journal: InMemoryJournal) {
    val id = WorkflowId("history-1")
    journal.complete(StepRef(id, "charge"), StepOutcome.Completed(payload = null))
    journal.complete(StepRef(id, "log"), StepOutcome.Completed(payload = null))
    journal.fail(StepRef(id, "notify"), StepOutcome.Failed("smtp down", retryable = true, attempt = 1))
    journal.recordIntent(StepRef(WorkflowId("wf-a"), "charge-card"), "wf-a:charge-card")
    journal.recordIntent(StepRef(WorkflowId("wf-b"), "email"), "wf-b:email")
    journal.resolveOrRegisterWait(SignalWaitRef(id, "await-a"), "a", null, Instant.EPOCH)
    journal.resolveOrRegisterWait(SignalWaitRef(id, "await-b"), "b", null, Instant.EPOCH)
    repeat(3) { check(journal.enqueue(ORDERS, null) is EnqueueResult.Accepted) }
    val dead = journal.enqueue(ORDERS, null)
    check(dead is EnqueueResult.Accepted)
    journal.deadLetterItem(dead.itemId)
    journal.upsertSchedule(ScheduleSpec(ScheduleId("nightly"), ScheduleTrigger.Cron("0 4 * * *")), Instant.EPOCH)
    val paused = ScheduleSpec(ScheduleId("paused"), ScheduleTrigger.Cron("0 5 * * *"))
    journal.upsertSchedule(paused, Instant.EPOCH)
    journal.pauseSchedule(ScheduleId("paused"))
}

/**
 * The console metrics summary page (issue #303, design notes D25 slice 7):
 * capability-read numbers per panel item — the unknown-side-effects count
 * among them, a journal read and never a link (issue #325) — the item-level
 * 501-equivalent notices when a capability is missing, and the event-time
 * meters rendered as links to the host's metrics endpoint — never faked
 * numbers.
 */
class ConsoleMetricsPageSpec : FunSpec({

    test("the panel renders the capability-read numbers and links the event-time meters") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedMetricsState(journal) }
        serve(journal, metricsPath = "/actuator/metrics") { app ->
            val html = app.client.get("/console/metrics").bodyAsText()
            val rows = html.replace(Regex("\\s+"), "") // table cells render on separate lines
            html shouldContain "<h1>Metrics</h1>"
            html shouldContain "href=\"/console/metrics\"" // the registry lists the page in the nav
            // Steps by status: statuses without rows report 0, like the Micrometer gauges.
            rows shouldContain "<td>COMPLETED</td><td>2</td>"
            rows shouldContain "<td>FAILED</td><td>1</td>"
            rows shouldContain "<td>RUNNING</td><td>0</td>"
            // The unknown-side-effects count is read from the journal — the number the gauge
            // scrapes — with a pointer to the page that resolves the intents, never a link.
            html shouldContain "Unknown side effects: 2 intents awaiting operator resolution"
            html shouldContain "<a href=\"/console/side-effects\">Side effects page</a>" // the item's pointer, not the nav
            html shouldContain "suspendo.sideeffects.unknown gauge scrapes"
            html shouldNotContain "href=\"/actuator/metrics/suspendo.sideeffects.unknown\""
            // Queue depth/dead over the registered spec domain.
            rows shouldContain "<td>orders</td><td>3</td><td>1</td>"
            rows shouldContain "<td>emails</td><td>0</td><td>0</td>"
            // Schedule rows grouped by status.
            rows shouldContain "<td>ACTIVE</td><td>1</td>"
            rows shouldContain "<td>PAUSED</td><td>1</td>"
            rows shouldContain "<td>COMPLETED</td><td>0</td>"
            // The open waits total, with its per-run cost stated.
            html shouldContain "Open waits: 2 waiting rows across every listed run"
            // The event-time meters, linked — never rendered as console-computed numbers.
            html shouldContain "href=\"/actuator/metrics/suspendo.retention.pruned\""
            html shouldContain "href=\"/actuator/metrics/suspendo.step.schema.mismatch\""
            html shouldContain "href=\"/actuator/metrics/suspendo.step.duration\""
            html shouldContain "cannot be reconstructed from the journal"
        }
    }

    test("without the host's metrics endpoint the meters render as names with the knob note") {
        val journal = InMemoryJournal(VirtualClock())
        serve(journal) { app ->
            val html = app.client.get("/console/metrics").bodyAsText()
            html shouldContain "suspendo.retention.pruned"
            html shouldContain "suspendo.step.schema.mismatch"
            html shouldContain "suspendo.step.duration"
            html shouldNotContain "suspendo.retention.pruned</a>"
            html shouldNotContain "href=\"/actuator/metrics"
            html shouldContain "metricsPath on ConsoleConfig"
            // An empty journal reads as zero — a number, never a blank item.
            html shouldContain "Unknown side effects: 0 intents awaiting operator resolution"
        }
    }

    test("each missing capability renders its item notice while the page still serves") {
        serve(MetricsListingOnlyJournal) { app ->
            val response = app.client.get("/console/metrics")
            response.status.value shouldBe 200 // no page-level gate: the summary survives partial capability
            val html = response.bodyAsText()
            html shouldContain "This panel needs a journal implementing dev.suspendo.core.StepStatusCounts"
            html shouldContain "This panel needs a journal implementing dev.suspendo.core.SideEffectResolutionOps"
            html shouldContain "This panel needs a journal implementing dev.suspendo.core.QueueJournal"
            html shouldContain "This panel needs a journal implementing dev.suspendo.core.ScheduleJournal"
            html shouldContain "This panel needs a journal implementing dev.suspendo.core.RunQuery"
        }
    }
})

/** A journal with the listing capability only — every other metrics item renders its notice. */
private object MetricsListingOnlyJournal : Journal, RunListing {
    override suspend fun runs(filter: RunListFilter): List<RunSummary> = emptyList()
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
}
