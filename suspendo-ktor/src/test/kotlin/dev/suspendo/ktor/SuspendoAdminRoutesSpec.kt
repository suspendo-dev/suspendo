package dev.suspendo.ktor

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.ktor.client.request.get
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.statement.bodyAsText
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The read-only admin routes (issue #28): disabled by default, run listing
 * and single-run detail over the journal's `RunListing` capability,
 * 200 / 404 / 501 status codes, fail-fast on a capability-less journal.
 *
 * The 501 case is wired directly through [suspendoAdminRoutes] because the
 * plugin itself refuses to start when admin is enabled without the
 * capability (its own spec pins that); here the branch is exercised as the
 * routes render it.
 */
class SuspendoAdminRoutesSpec : FunSpec({

    fun adminApp(configure: SuspendoConfig.() -> Unit): TestApplication = TestApplication {
        application { install(Suspendo) { configure() } }
    }

    test("admin is disabled by default") {
        val config = SuspendoConfig()
        config.admin shouldBe null
    }

    test("admin block creates the configuration; repeat calls reconfigure it") {
        val config = SuspendoConfig()
        config.admin { }
        config.admin?.basePath shouldBe "/admin"
        config.admin { basePath = "/ops" }
        config.admin?.basePath shouldBe "/ops"
    }

    test("disabled admin registers no routes") {
        val app = adminApp { journal = InMemoryJournal() }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs")
            response.status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("an empty capable journal lists an empty JSON array") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs")
            response.status.value shouldBe 200
            Json.parseToJsonElement(response.bodyAsText()).jsonArray shouldBe emptyList()
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a populated journal lists runs as JSON run summaries") {
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("""{"n":1}"""))
        journal.fail(StepRef(WorkflowId("wf-2"), "notify"), StepOutcome.Failed("smtp down", retryable = false))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs")
            response.status.value shouldBe 200

            val runs = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            runs.size shouldBe 2
            val first = runs.first().jsonObject
            first["workflowId"]?.jsonPrimitive?.content shouldBe "wf-1"
            first["statusCounts"]?.jsonObject?.get("COMPLETED")?.jsonPrimitive?.content shouldBe "1"
            first["lastActivityAt"] shouldBe JsonNull
            first["leasedBy"] shouldBe JsonNull
            first["leaseUntil"] shouldBe JsonNull
            runs.last().jsonObject["statusCounts"]?.jsonObject?.get("FAILED")?.jsonPrimitive?.content shouldBe "1"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("single run detail returns the run") {
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed(null))
        journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed(null))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/wf-2")
            response.status.value shouldBe 200
            val run = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            run["workflowId"]?.jsonPrimitive?.content shouldBe "wf-2"
            run["statusCounts"]?.jsonObject?.size shouldBe 1
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("single run detail for an unknown workflow id is 404 with a reason") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs/nope")
            response.status.value shouldBe 404
            val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            error["error"]?.jsonPrimitive?.content shouldContain "nope"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a journal without the RunListing capability is answered with 501") {
        // The plugin refuses to start when admin is enabled without the
        // capability (previous test), so the routes' own 501 answer to an
        // absent capability is exercised here directly, without the plugin.
        val app = TestApplication {
            application {
                install(ContentNegotiation) { json() }
                routing { suspendoAdminRoutes("/admin", listing = null) }
            }
        }
        app.client.get("/admin/runs").status.value shouldBe 501
        app.client.get("/admin/runs/wf-1").status.value shouldBe 501
    }

    test("enabling admin with a journal lacking the capability fails fast at startup") {
        val app = adminApp {
            journal = NoOpJournal
            admin { }
        }
        try {
            val thrown = shouldThrow<IllegalStateException> { runBlocking { app.start() } }
            thrown.message shouldContain "RunListing"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("custom basePath mounts the routes elsewhere") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { basePath = "/ops" }
        }
        try {
            runBlocking { app.start() }
            app.client.get("/ops/runs").status.value shouldBe 200
            app.client.get("/admin/runs").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a limit query bounds the listing over HTTP (issue #287)") {
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-page-a"), "charge"), StepOutcome.Completed(null))
        journal.complete(StepRef(WorkflowId("wf-page-b"), "charge"), StepOutcome.Completed(null))
        journal.complete(StepRef(WorkflowId("wf-page-c"), "charge"), StepOutcome.Completed(null))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs?limit=2")
            response.status.value shouldBe 200
            val runs = Json.parseToJsonElement(response.bodyAsText()).jsonArray
            runs.size shouldBe 2
            runs.first().jsonObject["workflowId"]?.jsonPrimitive?.content shouldBe "wf-page-a"
            runs.last().jsonObject["workflowId"]?.jsonPrimitive?.content shouldBe "wf-page-b"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a since query filters the listing over HTTP (issue #287)") {
        // The in-memory journal records no timestamps, so no run can date
        // itself strictly after the cursor — the honest empty answer the
        // contract pins, observed end to end over HTTP.
        val journal = InMemoryJournal()
        journal.complete(StepRef(WorkflowId("wf-since-a"), "charge"), StepOutcome.Completed(null))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs?since=2026-01-01T00:00:00Z")
            response.status.value shouldBe 200
            Json.parseToJsonElement(response.bodyAsText()).jsonArray shouldBe emptyList()
            // both filters together: still 200, still the backend's answer
            val combined = app.client.get("/admin/runs?since=2026-01-01T00:00:00Z&limit=5")
            combined.status.value shouldBe 200
            Json.parseToJsonElement(combined.bodyAsText()).jsonArray shouldBe emptyList()
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("an invalid since query is 400 with a reason (issue #287)") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/admin/runs?since=yesterday")
            response.status.value shouldBe 400
            val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            error["error"]?.jsonPrimitive?.content shouldContain "since"
            error["error"]?.jsonPrimitive?.content shouldContain "ISO-8601"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("an invalid limit query is 400 with a reason (issue #287)") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            for (raw in listOf("nope", "0", "-2")) {
                val response = app.client.get("/admin/runs?limit=$raw")
                response.status.value shouldBe 400
                val error = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                error["error"]?.jsonPrimitive?.content shouldContain "limit"
            }
        } finally {
            runBlocking { app.stop() }
        }
    }
})
