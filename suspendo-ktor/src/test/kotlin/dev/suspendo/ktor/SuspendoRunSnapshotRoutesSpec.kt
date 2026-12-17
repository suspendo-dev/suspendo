package dev.suspendo.ktor

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Instant

/**
 * The run-snapshot admin route (D24, issue #278): `GET
 * {basePath}/runs/{workflowId}/snapshot` renders the journal's per-run
 * `RunSnapshot` (`Suspendo.queryRun`'s answer) like the other admin listings
 * — 200 for a started run (mid-flight or terminal), 404 for a never-started
 * id, 501 when the journal lacks the `RunQuery` capability. The existing
 * run routes' behavior is untouched by the new registration.
 */

/** The mid-flight test run's completed step, as the wire must render it — payload-less. */
private val CHARGE_WIRE_ROW: JsonElement = Json.parseToJsonElement(
    """{"name":"charge","status":"COMPLETED","attempt":1,"retryable":null,"errorMessage":null,"schemaHash":null,"updatedAt":null}""",
)

class SuspendoRunSnapshotRoutesSpec : FunSpec({

    fun adminApp(configure: SuspendoConfig.() -> Unit): TestApplication = TestApplication {
        application { install(Suspendo) { configure() } }
    }

    test("a mid-flight run snapshots its header, steps, pending timer, and open wait over HTTP") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-midflight")
        // The shared RunQuery contract's mid-flight recipe (issue #277): one
        // completed step, a RUNNING header, one pending timer (plus a spent
        // one that must not list), one open wait (plus an already-expired
        // one that must not list).
        journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"amount":42}"""))
        journal.markRunning(StepRef(wf, "notify"))
        journal.scheduleTimer(TimerRecord(TimerRef(wf, "remind"), Instant.EPOCH, TimerStatus.SCHEDULED))
        val spent = TimerRecord(TimerRef(wf, "spent"), Instant.EPOCH, TimerStatus.SCHEDULED)
        journal.scheduleTimer(spent)
        journal.markTimerFired(spent.ref)
        journal.resolveOrRegisterWait(
            SignalWaitRef(wf, "approval"),
            "approve",
            Instant.parse("2100-01-01T00:00:00Z"),
            Instant.EPOCH,
        )
        journal.resolveOrRegisterWait(SignalWaitRef(wf, "skip"), "skip", Instant.EPOCH, Instant.EPOCH)

        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/wf-midflight/snapshot")
            response.status.value shouldBe 200

            val snapshot = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            snapshot["workflowId"]?.jsonPrimitive?.content shouldBe "wf-midflight"

            val header = snapshot["header"]?.jsonObject.shouldNotBeNull()
            header["status"]?.jsonPrimitive?.content shouldBe "RUNNING"
            header["updatedAt"]?.jsonPrimitive?.content shouldContain "T"
            header["fence"]?.jsonPrimitive?.content shouldBe "0"

            // Equality pins the whole wire row — payload-less, exactly as recorded.
            snapshot["steps"]?.jsonArray shouldBe listOf(CHARGE_WIRE_ROW)

            snapshot["pendingTimers"]?.jsonArray shouldBe listOf(
                Json.parseToJsonElement("""{"name":"remind","dueAt":"1970-01-01T00:00:00Z"}"""),
            )
            snapshot["openWaits"]?.jsonArray shouldBe listOf(
                Json.parseToJsonElement(
                    """{"name":"approval","signalName":"approve","deadline":"2100-01-01T00:00:00Z"}""",
                ),
            )
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a never-started id is 404 with a reason") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/nope/snapshot")
            response.status.value shouldBe 404
            val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            error["error"]?.jsonPrimitive?.content shouldContain "nope"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a terminal run snapshots its verdict with the recorded rows still listed") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-terminal")
        journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("42"))
        journal.markWorkflowCompleted(wf)

        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/wf-terminal/snapshot")
            response.status.value shouldBe 200
            val snapshot = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            snapshot["header"]?.jsonObject?.get("status")?.jsonPrimitive?.content shouldBe "COMPLETED"
            snapshot["steps"]?.jsonArray?.firstOrNull()?.jsonObject
                ?.get("name")?.jsonPrimitive?.content shouldBe "charge"
            snapshot["pendingTimers"]?.jsonArray shouldBe emptyList()
            snapshot["openWaits"]?.jsonArray shouldBe emptyList()
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a headerless run with step rows answers a null header, not 404") {
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-legacy"), "legacy"), StepOutcome.Completed(null))

        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/wf-legacy/snapshot")
            response.status.value shouldBe 200
            val snapshot = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            snapshot["header"] shouldBe JsonNull
            snapshot["steps"]?.jsonArray?.size shouldBe 1
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a journal without the RunQuery capability is answered with 501") {
        // The plugin only fail-fasts on RunListing; RunQuery stays optional
        // (501 per request, D24) — exercised directly without the plugin,
        // as the run-listing spec does for its capability-less branch.
        val app = TestApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { suspendoAdminRoutes("/admin", listing = null, query = null) }
            }
        }
        app.client.get("/admin/runs/wf-1/snapshot").status.value shouldBe 501
    }

    test("the existing run routes are unaffected by the snapshot registration") {
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed(null))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            app.client.get("/admin/runs").status.value shouldBe 200
            app.client.get("/admin/runs/wf-1").status.value shouldBe 200
            // The id segment never swallows the extra path segment: the
            // snapshot route answers under its own path only.
            app.client.get("/admin/runs/wf-1/snapshot").status.value shouldBe 200
        } finally {
            runBlocking { app.stop() }
        }
    }
})
