package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.SideEffectRecord
import dev.suspendo.core.SideEffectResolutionOps
import dev.suspendo.core.SideEffectResolutionResult
import dev.suspendo.core.SideEffectStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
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
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/**
 * Records one INTENT_RECORDED intent at (workflowId, stepName) with the derived key.
 */
private suspend fun InMemoryJournal.unknownIntent(workflowId: String, stepName: String): StepRef {
    val ref = StepRef(WorkflowId(workflowId), stepName)
    recordIntent(ref, "$workflowId:$stepName")
    return ref
}

/**
 * Posts one resolution form and returns the redirect target's rendered body —
 * the flash lands there (the 303 itself is pinned, never followed silently).
 */
// LongParameterList: the post's field set — the app, the row's identity, the action verb,
// and the single optional free-text field two of the three actions carry.
@Suppress("LongParameterList")
private suspend fun postResolution(
    app: TestApplication,
    workflowId: String,
    stepName: String,
    action: String,
    field: Pair<String, String>? = null,
): String {
    val redirected = app.client.submitForm(
        url = "/console/side-effects",
        formParameters = parameters {
            append("workflowId", workflowId)
            append("stepName", stepName)
            append("action", action)
            field?.let { (name, value) -> append(name, value) }
        },
    )
    redirected.status.value shouldBe 303
    return app.client.get(redirected.headers[HttpHeaders.Location]!!).bodyAsText()
}

/**
 * A resolution-capable journal whose three resolution ops always answer
 * LIVE_LEASE — the testkit journal never holds worker leases, so the refusal
 * needs a fake (the Ktor side-effect routes spec's shape).
 */
private class LiveLeaseJournal(val delegate: InMemoryJournal = InMemoryJournal()) :
    Journal by delegate, RunListing by delegate, SideEffectResolutionOps {
    override suspend fun listUnknownSideEffects(): List<SideEffectRecord> = delegate.listUnknownSideEffects()
    override suspend fun countUnknownSideEffects(): Int = delegate.countUnknownSideEffects()
    override suspend fun resolveCompleted(ref: StepRef, payload: String?) = SideEffectResolutionResult.LIVE_LEASE
    override suspend fun resolveFailed(ref: StepRef, message: String?) = SideEffectResolutionResult.LIVE_LEASE
    override suspend fun allowRetry(ref: StepRef) = SideEffectResolutionResult.LIVE_LEASE
}

/** A console app whose journal is [journal] and whose declared maxKeyAge guardrail is [maxKeyAge]. */
private fun consoleApp(journal: Journal, maxKeyAge: kotlin.time.Duration? = null): TestApplication =
    TestApplication {
        application {
            install(SuspendoConsole) {
                this.journal = journal
                sideEffectMaxKeyAge = maxKeyAge
            }
        }
    }

/**
 * The console side-effect resolution page (issue #302, design notes D25
 * slice 6): the unknown list's ages and guardrail callout, the three guarded
 * forms' applied and refused outcomes (live lease included), and the
 * capability-missing state.
 */
class ConsoleSideEffectsPageSpec : FunSpec({

    test("the list renders seeded unknown intents with ages and hides resolved ones") {
        val clock = VirtualClock(Instant.now().minusSeconds(90))
        val journal = InMemoryJournal(clock = clock)
        runBlocking {
            journal.unknownIntent("wf-1", "charge")
            val done = journal.unknownIntent("wf-2", "notify")
            journal.completeSideEffect(done, """{"sent":true}""")
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            val html = app.client.get("/console/side-effects").bodyAsText()
            html shouldContain "href=\"/console/side-effects\"" // the registry lists the page in the nav
            html shouldContain "<td>wf-1</td>"
            html shouldContain "<td>charge</td>"
            html shouldContain "wf-1:charge" // the persisted idempotency key
            html shouldContain "PT1M" // the age renders in the admin listing's ISO-8601 shape
            html shouldNotContain "<td>wf-2</td>" // a resolved record stays off the unknown list
            html shouldNotContain "past maxKeyAge" // no guardrail declared — no callout
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("keys past the declared maxKeyAge guardrail are called out, fresher keys are not") {
        val clock = VirtualClock(Instant.now().minusSeconds(3 * 3600))
        val journal = InMemoryJournal(clock = clock)
        runBlocking {
            journal.unknownIntent("wf-old", "charge")
            clock.advanceBy(2.hours) // the second intent is recorded one virtual hour later
            journal.unknownIntent("wf-new", "notify")
        }
        val app = consoleApp(journal, maxKeyAge = 90.minutes)
        try {
            runBlocking { app.start() }
            val html = app.client.get("/console/side-effects").bodyAsText()
            html shouldContain "maxKeyAge guardrail (PT1H30M)" // the declared guardrail is stated
            html shouldContain "past maxKeyAge" // the ~3h-old charge key is called out
            html.split("past maxKeyAge").size - 1 shouldBe 1 // and the ~1h-old notify key is not
            html shouldContain "<td>wf-new</td>"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("resolve-complete renders success, already-resolved, and not-found; a blank payload stores null") {
        val journal = InMemoryJournal()
        val ref = StepRef(WorkflowId("wf-c"), "charge")
        val blankRef = StepRef(WorkflowId("wf-b"), "notes")
        runBlocking {
            journal.recordIntent(ref, "key-c")
            journal.recordIntent(blankRef, "key-b")
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            postResolution(app, "wf-c", "charge", "resolve-complete", "payload" to """{"id":"ch_1"}""")
                .shouldContain("side effect 'charge' in workflow 'wf-c' resolved as completed")
            runBlocking {
                journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.COMPLETED
                journal.lookupSideEffect(ref)?.payload shouldBe """{"id":"ch_1"}"""
            }
            app.client.get("/console/side-effects").bodyAsText() shouldNotContain "<td>charge</td>"
            postResolution(app, "wf-c", "charge", "resolve-complete")
                .shouldContain("side effect 'charge' in workflow 'wf-c' is already resolved")
            postResolution(app, "wf-x", "charge", "resolve-complete")
                .shouldContain("no side effect 'charge' in workflow 'wf-x'")
            postResolution(app, "wf-b", "notes", "resolve-complete") // the payload field left blank
            runBlocking { journal.lookupSideEffect(blankRef)?.payload.shouldBeNull() }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("resolve-fail renders success, already-resolved, and not-found") {
        val journal = InMemoryJournal()
        val ref = StepRef(WorkflowId("wf-f"), "notify")
        runBlocking { journal.recordIntent(ref, "key-f") }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            postResolution(app, "wf-f", "notify", "resolve-fail", "message" to "bounced")
                .shouldContain("side effect 'notify' in workflow 'wf-f' resolved as failed")
            runBlocking {
                journal.lookupSideEffect(ref)?.status shouldBe SideEffectStatus.FAILED
                journal.lookupSideEffect(ref)?.errorMessage shouldBe "bounced"
            }
            postResolution(app, "wf-f", "notify", "resolve-fail")
                .shouldContain("side effect 'notify' in workflow 'wf-f' is already resolved")
            postResolution(app, "wf-x", "notify", "resolve-fail")
                .shouldContain("no side effect 'notify' in workflow 'wf-x'")
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("allow-retry clears the intent, never a resolved row, and answers not-found and the unsupported verb") {
        val journal = InMemoryJournal()
        val ref = StepRef(WorkflowId("wf-r"), "ship")
        val done = StepRef(WorkflowId("wf-d"), "notify")
        runBlocking {
            journal.recordIntent(ref, "key-r")
            journal.recordIntent(done, "key-d")
            journal.completeSideEffect(done, "x")
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            postResolution(app, "wf-r", "ship", "allow-retry")
                .shouldContain("side effect 'ship' in workflow 'wf-r' cleared for retry")
            runBlocking { journal.lookupSideEffect(ref).shouldBeNull() }
            postResolution(app, "wf-r", "ship", "allow-retry")
                .shouldContain("no side effect 'ship' in workflow 'wf-r'")
            // The refused retry-clear leaves the resolved row untouched:
            postResolution(app, "wf-d", "notify", "allow-retry")
                .shouldContain("side effect 'notify' in workflow 'wf-d' is already resolved")
            runBlocking { journal.lookupSideEffect(done).shouldNotBeNull() }
            postResolution(app, "wf-d", "notify", "nope")
                .shouldContain("unsupported side-effect resolution action 'nope'")
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a live lease renders the LIVE_LEASE refusal for all three forms and leaves the row unknown") {
        val journal = LiveLeaseJournal()
        runBlocking { journal.delegate.unknownIntent("wf-1", "charge") }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            listOf("resolve-complete", "resolve-fail", "allow-retry").forEach { action ->
                postResolution(app, "wf-1", "charge", action)
                    .shouldContain("workflow 'wf-1' currently holds a live lease")
            }
            runBlocking { journal.delegate.listUnknownSideEffects().size shouldBe 1 }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("without the SideEffectResolutionOps capability the page hides from the nav and answers the 501-equivalent") {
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
        app.client.get("/console").bodyAsText() shouldNotContain "href=\"/console/side-effects\""
        val response = app.client.get("/console/side-effects")
        response.status.value shouldBe 501
        response.bodyAsText() shouldContain "dev.suspendo.core.SideEffectResolutionOps"
    }
})
