package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.ktor.Suspendo
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.parameters
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.hours

/**
 * The console retention page (issue #303, design notes D25 slice 7): the
 * `countPrunable` dry run over seeded prunable headers, the one-batch prune's
 * honest per-table flash, the admin route's parameter validation, the
 * scheduled-prune state rendered from what the console can observe, and the
 * capability-missing state.
 */
class ConsoleRetentionPageSpec : FunSpec({

    test("the dry run renders the seeded prunable count — terminal age only, never RUNNING, never fresh") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock)
        runBlocking {
            repeat(2) { journal.markWorkflowCompleted(WorkflowId("history-completed-$it")) }
            journal.markWorkflowFailed(WorkflowId("history-failed"))
            journal.markRunning(StepRef(WorkflowId("history-running"), "charge")) // RUNNING header, old at cutoff
            clock.advanceBy(Duration.ofHours(200))
            journal.markWorkflowCompleted(WorkflowId("history-fresh")) // terminal, but younger than the cutoff
        }
        serve(journal) { app ->
            val html = app.client.get("/console/retention?retention=PT168H").bodyAsText()
            html shouldContain "<h1>Retention</h1>"
            html shouldContain "Prunable runs at retention PT168H: 3"
            html shouldContain "href=\"/console/retention\"" // the registry lists the page in the nav
            html shouldContain "There is no prune-all" // the D25 posture, stated on the page
        }
    }

    test("the dry run's malformed retention renders the admin route's 400 wording") {
        val journal = InMemoryJournal()
        serve(journal) { app ->
            val bogus = app.client.get("/console/retention?retention=bogus")
            bogus.status.value shouldBe 400
            bogus.bodyAsText() shouldContain "invalid retention 'bogus' — expected an ISO-8601 duration"
            val negative = app.client.get("/console/retention?retention=-PT1H")
            negative.status.value shouldBe 400
            negative.bodyAsText() shouldContain "invalid retention '-PT1H' — must not be negative"
        }
    }

    test("the prune form executes one bounded batch and renders the honest per-table counts as the flash") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock)
        runBlocking {
            journal.markRunning(StepRef(WorkflowId("history-1"), "charge"))
            journal.complete(StepRef(WorkflowId("history-1"), "charge"), StepOutcome.Completed(payload = null))
            journal.scheduleTimer(
                TimerRecord(TimerRef(WorkflowId("history-1"), "retry"), Instant.EPOCH.plusSeconds(60), TimerStatus.SCHEDULED),
            )
            journal.publishEventRecord(WorkflowId("history-1"), "charged", "payload")
            journal.markWorkflowCompleted(WorkflowId("history-1"))
            clock.advanceBy(Duration.ofHours(200))
        }
        serve(journal) { app ->
            val redirected = app.client.submitForm(
                url = "/console/retention",
                formParameters = parameters { append("retention", "PT168H") }, // blank batchSize — the default
            )
            redirected.status.value shouldBe 303
            val html = app.client.get(redirected.headers[HttpHeaders.Location]!!).bodyAsText()
            html shouldContain
                "Pruned 1 runs — steps 1, timers 1, signals 0, signal waits 0, side effects 0, " +
                "queue items 0, events 1"
        }
    }

    test("the batchSize cap applies — one click deletes at most 1000 runs (the admin route's cap)") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock)
        runBlocking {
            repeat(1001) { journal.markWorkflowCompleted(WorkflowId("bulk-$it")) }
            clock.advanceBy(Duration.ofHours(200))
        }
        serve(journal) { app ->
            val redirected = app.client.submitForm(
                url = "/console/retention",
                formParameters = parameters {
                    append("retention", "PT168H")
                    append("batchSize", "5000")
                },
            )
            redirected.status.value shouldBe 303
            val html = app.client.get(redirected.headers[HttpHeaders.Location]!!).bodyAsText()
            html shouldContain "Pruned 1000 runs"
        }
    }

    test("the prune form's malformed input renders the admin route's 400 wording inline") {
        val journal = InMemoryJournal()
        serve(journal) { app ->
            val missingRetention = app.client.submitForm(
                url = "/console/retention",
                formParameters = parameters { append("batchSize", "10") },
            )
            missingRetention.status.value shouldBe 400
            missingRetention.bodyAsText() shouldContain
                "missing required retention — an ISO-8601 duration, e.g. retention=PT168H"
            val badBatch = app.client.submitForm(
                url = "/console/retention",
                formParameters = parameters { append("retention", "PT168H"); append("batchSize", "abc") },
            )
            badBatch.status.value shouldBe 400
            badBatch.bodyAsText() shouldContain "invalid batchSize 'abc' — expected a positive integer"
        }
    }

    test("the scheduled-prune state renders the console module's blind spot honestly when no loop is enabled") {
        val journal = InMemoryJournal()
        serve(journal) { app ->
            val html = app.client.get("/console/retention").bodyAsText()
            html shouldContain "No scheduled prune loop is visible from the console module"
            html shouldNotContain "A scheduled prune loop is active"
        }
    }

    test("the scheduled-prune state names the Ktor-hosted loop when the host enables it") {
        val journal = InMemoryJournal()
        val app = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = journal
                    retention { retention = 168.hours }
                }
                install(SuspendoConsole) { this.journal = journal }
            }
        }
        try {
            runBlocking { app.start() }
            val html = app.client.get("/console/retention").bodyAsText()
            html shouldContain "A scheduled prune loop is active in this application"
            html shouldContain "not visible to the console module" // its config stays outside the console's view
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the capability-missing state answers the 501-equivalent notice and hides the nav link") {
        // Mounted directly, like the queues spec's case: NoOpJournal implements no
        // optional capability, and the plugin's install would fail-fast on it (the
        // RunListing requirement) before the registry's gate could be exercised.
        val app = TestApplication {
            application {
                suspendoConsoleRoutes(
                    ConsoleContext(
                        basePath = "/console",
                        journal = NoOpJournal,
                        pageSize = 50,
                        pages = defaultConsolePages,
                    ),
                )
            }
        }
        app.client.get("/console").bodyAsText() shouldNotContain "href=\"/console/retention\""
        val response = app.client.get("/console/retention")
        response.status.value shouldBe 501
        response.bodyAsText() shouldContain "dev.suspendo.core.RetentionOps"
        val posted = app.client.submitForm(
            url = "/console/retention",
            formParameters = parameters { append("retention", "PT168H") },
        )
        posted.status.value shouldBe 501 // the form-post route sits behind the same gate
    }
})

/** A console app whose journal is [journal]. */
private fun retentionApp(journal: Journal): TestApplication = TestApplication {
    application {
        install(SuspendoConsole) { this.journal = journal }
    }
}

/** Serves [block] against a running console bound to [journal], stopping it after. */
private fun serve(journal: Journal, block: suspend (TestApplication) -> Unit) {
    val app = retentionApp(journal)
    try {
        runBlocking { app.start(); block(app) }
    } finally {
        runBlocking { app.stop() }
    }
}
