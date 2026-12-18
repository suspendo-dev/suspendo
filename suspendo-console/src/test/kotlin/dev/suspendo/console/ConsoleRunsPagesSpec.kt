package dev.suspendo.console

import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.Journal
import dev.suspendo.core.JsonStepCodec
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSummary
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.WorkflowHeaderTouch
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
import kotlinx.serialization.serializer
import java.time.Instant

/**
 * The console's runs list and run detail pages (issues #298/#299, design
 * notes D25 slices 2–3): the listing's filters and pagination; the detail
 * page's snapshot sections and its two honest states; the retry/kill forms'
 * three `AdminWriteOps` typed outcomes rendered as the flash (over a canned
 * write-capability fake — the half the testkit lacks); and the opt-in typed
 * result peek's decoded value, drift message, and payload-less default.
 */
class ConsoleRunsPagesSpec : FunSpec({

    test("the runs listing renders the seeded runs and links each to its detail page") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val html = app.client.get("/console/runs").bodyAsText()
            html shouldContain "<h1>Runs</h1>"
            html shouldContain "orders-alpha-1"
            html shouldContain "orders-alpha-2"
            html shouldContain "payments-beta-9"
            html shouldContain "href=\"/console/runs/orders-alpha-1\""
            html shouldContain "COMPLETED 1" // status counts render as text
            html shouldContain "materializes whole" // the honest ceiling, stated on the page
        }
    }

    test("the id-substring filter narrows the listing in memory") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val html = app.client.get("/console/runs?q=alpha").bodyAsText()
            html shouldContain "orders-alpha-1"
            html shouldNotContain "payments-beta-9"
            val none = app.client.get("/console/runs?q=missing-id").bodyAsText()
            none shouldContain "No runs match."
        }
    }

    test("the status filter matches runs carrying a step row in that status") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val failed = app.client.get("/console/runs?status=FAILED").bodyAsText()
            failed shouldContain "orders-alpha-1"
            failed shouldNotContain "orders-alpha-2"
            failed shouldNotContain "payments-beta-9"
            // The honest in-memory limitation: the testkit journal records no
            // RUNNING step rows (RUNNING is lease state), so this matches nothing.
            val running = app.client.get("/console/runs?status=RUNNING").bodyAsText()
            running shouldContain "No runs match."
            // A status outside the enum matches nothing, never everything.
            val bogus = app.client.get("/console/runs?status=BOGUS").bodyAsText()
            bogus shouldContain "No runs match."
        }
    }

    test("pagination bounds the listing at the configured page size") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedNumberedRuns(journal, "page-run", 60) }
        serve(journal) { app ->
            val page1 = app.client.get("/console/runs").bodyAsText()
            page1 shouldContain "page-run-050" // the 50th run, the configured page size
            page1 shouldNotContain "page-run-051"
            page1 shouldContain "Page 1 of 2"
            val page2 = app.client.get("/console/runs?page=2").bodyAsText()
            page2 shouldContain "page-run-051"
            page2 shouldContain "page-run-060"
            page2 shouldNotContain "page-run-050"
            // Beyond-the-end and malformed page numbers clamp into range.
            app.client.get("/console/runs?page=99").bodyAsText() shouldContain "page-run-060"
            app.client.get("/console/runs?page=abc").bodyAsText() shouldContain "page-run-001"
        }
    }

    test("a configured page size over 500 caps at 500 (the queue-items route's limit)") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedNumberedRuns(journal, "cap-run", 501) }
        serve(journal, configure = { this.pageSize = 1000 }) { app ->
            val page1 = app.client.get("/console/runs").bodyAsText()
            page1 shouldContain "cap-run-500" // the cap, not the configured 1000
            page1 shouldNotContain "cap-run-501"
            page1 shouldContain "Page 1 of 2"
            app.client.get("/console/runs?page=2").bodyAsText() shouldContain "cap-run-501"
        }
    }

    test("pagination links preserve the applied filters") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedNumberedRuns(journal, "page-run", 60) }
        serve(journal) { app ->
            val html = app.client.get("/console/runs?q=page-run&status=COMPLETED").bodyAsText()
            html shouldContain "href=\"/console/runs?q=page-run&amp;status=COMPLETED&amp;page=2\""
            html shouldContain "Next"
        }
    }

    test("the run detail renders a mid-flight snapshot's four sections") {
        val journal = InMemoryJournal(VirtualClock(Instant.parse("2026-12-19T12:00:00Z")))
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val response = app.client.get("/console/runs/payments-beta-9")
            response.status.value shouldBe 200
            val html = response.bodyAsText()
            html shouldContain "Run payments-beta-9"
            html shouldContain "no-guarded-touch" // D24's rule rendered in the page's own docs
            // Header: status, updatedAt, fence.
            html shouldContain "RUNNING"
            html shouldContain "2026-12-19T12:00:00Z"
            html shouldContain "Fence"
            // Payload-less step rows with schemaHash.
            html shouldContain "charge"
            html shouldContain "sha-256-ghi"
            // SCHEDULED timers.
            html shouldContain "Pending timers"
            html shouldContain "retry-backoff"
            html shouldContain "2026-12-20T00:00:00Z"
            // Open waits with their signal name and pinned deadline.
            html shouldContain "Open waits"
            html shouldContain "await-approval"
            html shouldContain "approve"
            html shouldContain "2026-12-21T00:00:00Z"
            html shouldContain "no deadline"
            html shouldNotContain "<th>Result</th>" // no registrations — the steps table stays as before
        }
    }

    test("a null schemaHash renders as pre-guardrail and a failed row renders its failure detail") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val html = app.client.get("/console/runs/orders-alpha-1").bodyAsText()
            html shouldContain "pre-guardrail"
            html shouldContain "smtp down"
        }
    }

    test("a never-started id answers the not-found page") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val response = app.client.get("/console/runs/never-started")
            response.status.value shouldBe 404
            val html = response.bodyAsText()
            html shouldContain "Never started"
            html shouldContain "no header row and no child rows"
        }
    }

    test("a journal without RunQuery answers the 501-equivalent notice and the detail page stays out of the nav") {
        serve(ListingOnlyJournal) { app ->
            val response = app.client.get("/console/runs/anything")
            response.status.value shouldBe 501
            response.bodyAsText() shouldContain "RunQuery"
            val listing = app.client.get("/console/runs").bodyAsText()
            listing shouldContain "href=\"/console/runs\"" // the Runs nav entry, RunListing-capable
            listing shouldNotContain "href=\"/console/runs/{workflowId}\"" // the detail template never in nav
        }
    }

    test("the run actions render only when the journal backs them — never a button it cannot back") {
        val writeOps = WriteOpsJournal(snapshot = peekSnapshot("write-ops-1"), writeResult = AdminWriteResult.ACCEPTED)
        serve(writeOps) { app ->
            val html = app.client.get("/console/runs/write-ops-1").bodyAsText()
            html shouldContain "Run actions"
            html shouldContain "action=\"/console/runs/write-ops-1\""
            html shouldContain "Retry run"
            html shouldContain "Kill run"
        }
        val noWriteOps = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(noWriteOps) }
        serve(noWriteOps) { app ->
            val html = app.client.get("/console/runs/orders-alpha-1").bodyAsText()
            html shouldNotContain "Run actions"
            html shouldNotContain "Retry run"
            html shouldNotContain "Kill run"
        }
    }

    test("the retry and kill forms render each typed outcome: accepted, not-found, live-lease") {
        listOf("retry" to "retried", "kill" to "killed").forEach { (action, applied) ->
            listOf(
                AdminWriteResult.ACCEPTED to "run 'write-ops-1' $applied",
                AdminWriteResult.NOT_FOUND to "no run with workflow id 'write-ops-1'",
                AdminWriteResult.LIVE_LEASE to "run 'write-ops-1' currently holds a live lease",
            ).forEach { (result, flash) ->
                val journal = WriteOpsJournal(snapshot = peekSnapshot("write-ops-1"), writeResult = result)
                serve(journal) { app ->
                    postRunAction(app, "write-ops-1", action) shouldContain flash
                }
            }
        }
        // The applied cases reached the journal — the flash is never a silent success.
        listOf("retry", "kill").forEach { action ->
            val journal = WriteOpsJournal(snapshot = peekSnapshot("write-ops-1"), writeResult = AdminWriteResult.ACCEPTED)
            serve(journal) { app ->
                postRunAction(app, "write-ops-1", action)
                journal.appliedOps shouldBe listOf("$action:write-ops-1")
            }
        }
    }

    test("a hand-addressed run-action post on a write-less journal answers the 501-equivalent") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedRuns(journal) }
        serve(journal) { app ->
            val response = app.client.submitForm(
                url = "/console/runs/orders-alpha-1",
                formParameters = parameters { append("action", "retry") },
            )
            response.status.value shouldBe 501
            response.bodyAsText() shouldContain "dev.suspendo.core.AdminWriteOps"
        }
    }

    test("the registered peek renders the decoded value and the honest not-completed/valueless states") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedPeekRun(journal) }
        serve(journal, configure = {
            stepPeeks += chargePeek
            stepPeeks += notePeek
            stepPeeks += auditPeek
        }) { app ->
            val html = app.client.get("/console/runs/peek-run-1").bodyAsText()
            html shouldContain "<th>Result</th>" // the opt-in column appears with the first registration
            html shouldContain "<td>42</td>" // 'charge' decoded through the registered serializer
            html shouldContain "completed without a value" // 'note' — a payloadless completion
            html shouldContain "not completed" // 'audit' — still RUNNING, nothing recorded to read
        }
    }

    test("a drifted payload renders the PayloadDecodeException message as the row's result") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking {
            journal.complete(
                StepRef(WorkflowId("drift-run-1"), "charge"),
                StepOutcome.Completed(payload = "not-json", schemaHash = "hash"),
            )
        }
        serve(journal, configure = {
            stepPeeks += chargePeek
        }) { app ->
            val html = app.client.get("/console/runs/drift-run-1").bodyAsText()
            // The codec wraps the serializer's failure — the message, never a raw exception.
            html shouldContain "Malformed step payload (expected kotlin.Int)"
        }
    }

    test("unregistered steps stay payload-less — the registered peek never leaks their payloads") {
        val journal = InMemoryJournal(VirtualClock())
        runBlocking { seedPeekRun(journal, withNotifyPayload = true) }
        serve(journal, configure = {
            stepPeeks += chargePeek // 'notify' carries a recorded payload but no registration
        }) { app ->
            val html = app.client.get("/console/runs/peek-run-1").bodyAsText()
            html shouldContain "<td>42</td>"
            html shouldNotContain "notify-secret-value"
            html shouldContain "<td>—</td>" // the unregistered row's Result cell stays empty
        }
    }
})

private fun consoleApp(
    journal: Journal,
    pageSize: Int = 50,
    configure: ConsoleConfig.() -> Unit = {},
): TestApplication = TestApplication {
    application {
        install(SuspendoConsole) {
            this.journal = journal
            this.pageSize = pageSize
            configure()
        }
    }
}

/**
 * Serves [block] against a running console bound to [journal], stopping it
 * after; [configure] applies extra install settings (page size overrides, the
 * peek registrations).
 */
private fun serve(
    journal: Journal,
    configure: ConsoleConfig.() -> Unit = {},
    block: suspend (TestApplication) -> Unit,
) {
    val app = consoleApp(journal, 50, configure)
    try {
        runBlocking { app.start(); block(app) }
    } finally {
        runBlocking { app.stop() }
    }
}

/**
 * Posts one run-action form and returns the redirect target's rendered body —
 * the flash lands there (the 303 itself is pinned, never followed silently).
 */
private suspend fun postRunAction(app: TestApplication, id: String, action: String): String {
    val redirected = app.client.submitForm(
        url = "/console/runs/$id",
        formParameters = parameters { append("action", action) },
    )
    redirected.status.value shouldBe 303
    return app.client.get(redirected.headers[HttpHeaders.Location]!!).bodyAsText()
}

/**
 * A minimal run snapshot — the detail page's GET answer for the write-ops
 * fake's id (a headerless, childless run is a valid snapshot shape).
 */
private fun peekSnapshot(id: String): RunSnapshot =
    RunSnapshot(WorkflowId(id), header = null, steps = emptyList(), pendingTimers = emptyList(), openWaits = emptyList())

/** The fixture peek registrations — the typed result peeks the specs bind. */
private val chargePeek = StepResultPeek.of<Int>("charge")
private val notePeek = StepResultPeek.of<String?>("note")
private val auditPeek = StepResultPeek.of<Int>("audit")

/**
 * The peek fixture run: `charge` completed with a recorded payload (the
 * decoded case), `note` completed without a value (the payloadless case),
 * `audit` FAILED (the not-completed case — a running step is lease state the
 * testkit journal never lists as a snapshot row) — and, on demand, `notify`
 * completed with a payload but no registration (the payload-less default).
 */
private suspend fun seedPeekRun(journal: InMemoryJournal, withNotifyPayload: Boolean = false) {
    val id = WorkflowId("peek-run-1")
    val codec = JsonStepCodec()
    journal.complete(StepRef(id, "charge"), StepOutcome.Completed(payload = codec.encode(42, serializer<Int>()), schemaHash = "hash-1"))
    journal.complete(StepRef(id, "note"), StepOutcome.Completed(payload = null, schemaHash = "hash-2"))
    journal.fail(StepRef(id, "audit"), StepOutcome.Failed("boom", retryable = true, attempt = 2))
    if (withNotifyPayload) {
        journal.complete(
            StepRef(id, "notify"),
            StepOutcome.Completed(payload = codec.encode("notify-secret-value", serializer<String>()), schemaHash = "hash-3"),
        )
    }
}

// Three runs, ids ascending; orders-alpha-1 carries a FAILED step (failure
// detail) and a pre-guardrail COMPLETED one (schemaHash null); beta-9 is
// mid-flight (RUNNING header, scheduled timer, two open waits).
private suspend fun seedRuns(journal: InMemoryJournal) {
    val alpha1 = WorkflowId("orders-alpha-1")
    journal.complete(StepRef(alpha1, "charge"), StepOutcome.Completed(payload = null, schemaHash = null))
    journal.fail(StepRef(alpha1, "notify"), StepOutcome.Failed("smtp down", retryable = true, attempt = 3))
    val alpha2 = WorkflowId("orders-alpha-2")
    journal.complete(StepRef(alpha2, "charge"), StepOutcome.Completed(payload = null, schemaHash = "sha-256-def"))
    val beta = WorkflowId("payments-beta-9")
    journal.markRunning(StepRef(beta, "charge"))
    journal.complete(StepRef(beta, "charge"), StepOutcome.Completed(payload = null, schemaHash = "sha-256-ghi"))
    journal.scheduleTimer(
        TimerRecord(TimerRef(beta, "retry-backoff"), Instant.parse("2026-12-20T00:00:00Z"), TimerStatus.SCHEDULED),
    )
    journal.resolveOrRegisterWait(
        SignalWaitRef(beta, "await-approval"), "approve", Instant.parse("2026-12-21T00:00:00Z"), Instant.EPOCH,
    )
    journal.resolveOrRegisterWait(SignalWaitRef(beta, "await-release"), "release", deadline = null, now = Instant.EPOCH)
}

/** Seeds [count] runs of one completed step each, ids ascending (`prefix-001` ...). */
private suspend fun seedNumberedRuns(journal: InMemoryJournal, prefix: String, count: Int) {
    for (i in 1..count) {
        val id = WorkflowId("$prefix-${i.toString().padStart(3, '0')}")
        journal.complete(StepRef(id, "only"), StepOutcome.Completed(payload = null, schemaHash = "hash"))
    }
}

/**
 * A journal with the runs listing but no `RunQuery` — the capability-missing
 * state's driver: the console installs (the install gate needs only
 * `RunListing`) and the detail route answers its 501-equivalent notice.
 */
private object ListingOnlyJournal : Journal, RunListing {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun runs(filter: RunListFilter): List<RunSummary> = emptyList()
}

/**
 * A run-detail-capable journal with a canned [AdminWriteOps] answer — the
 * write-half fake the testkit lacks (its journals implement none of the write
 * capabilities, by design). Records each applied op so a spec can pin that
 * ACCEPTED actually reached the journal, never rendered as a flash alone.
 */
private class WriteOpsJournal(
    private val snapshot: RunSnapshot?,
    private val writeResult: AdminWriteResult,
) : Journal, RunListing, RunQuery, AdminWriteOps {
    val appliedOps = mutableListOf<String>()

    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun runs(filter: RunListFilter): List<RunSummary> = emptyList()
    override suspend fun queryRun(workflowId: WorkflowId): RunSnapshot? = snapshot
    override suspend fun retry(workflowId: WorkflowId): AdminWriteResult {
        appliedOps += "retry:${workflowId.value}"
        return writeResult
    }

    override suspend fun kill(workflowId: WorkflowId): AdminWriteResult {
        appliedOps += "kill:${workflowId.value}"
        return writeResult
    }
}
