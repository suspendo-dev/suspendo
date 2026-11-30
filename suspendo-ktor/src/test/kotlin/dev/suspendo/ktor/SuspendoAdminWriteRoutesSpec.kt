package dev.suspendo.ktor

import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Admin write routes (`POST {basePath}/runs/{workflowId}/retry` and `/kill`):
 * 202 Accepted, 404 Not Found, 409 Conflict (live lease), 501 Not Implemented
 * when the journal lacks [AdminWriteOps], and custom `basePath` mounting.
 */
class SuspendoAdminWriteRoutesSpec : FunSpec({

    class StubWriteJournal(
        private val delegate: InMemoryJournal = InMemoryJournal(),
        private val results: MutableMap<WorkflowId, AdminWriteResult> = mutableMapOf(),
    ) : Journal by delegate, RunListing by delegate, AdminWriteOps {
        val retried = mutableListOf<WorkflowId>()
        val killed = mutableListOf<WorkflowId>()

        override suspend fun retry(workflowId: WorkflowId): AdminWriteResult {
            retried += workflowId
            return results[workflowId] ?: AdminWriteResult.NOT_FOUND
        }

        override suspend fun kill(workflowId: WorkflowId): AdminWriteResult {
            killed += workflowId
            return results[workflowId] ?: AdminWriteResult.NOT_FOUND
        }
    }

    fun adminApp(configure: SuspendoConfig.() -> Unit): TestApplication = TestApplication {
        application { install(Suspendo) { configure() } }
    }

    test("POST retry returns 202 when accepted") {
        val journal = StubWriteJournal(results = mutableMapOf(WorkflowId("wf-1") to AdminWriteResult.ACCEPTED))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.post("/admin/runs/wf-1/retry")
            response.status.value shouldBe 202
            val body = Json.parseToJsonElement(response.bodyAsText()).jsonObject
            body["workflowId"]?.jsonPrimitive?.content shouldBe "wf-1"
            body["action"]?.jsonPrimitive?.content shouldBe "retry"
            body["status"]?.jsonPrimitive?.content shouldBe "accepted"
            journal.retried shouldBe listOf(WorkflowId("wf-1"))
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retry returns 404 for unknown run and 409 for live lease") {
        val journal = StubWriteJournal(results = mutableMapOf(WorkflowId("wf-live") to AdminWriteResult.LIVE_LEASE))
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val notFound = app.client.post("/admin/runs/missing/retry")
            notFound.status.value shouldBe 404
            Json.parseToJsonElement(notFound.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain "missing"

            val conflict = app.client.post("/admin/runs/wf-live/retry")
            conflict.status.value shouldBe 409
            Json.parseToJsonElement(conflict.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain "live lease"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST kill returns 202 when accepted, 404 when unknown, and 409 on live lease") {
        val journal = StubWriteJournal(
            results = mutableMapOf(
                WorkflowId("wf-1") to AdminWriteResult.ACCEPTED,
                WorkflowId("wf-live") to AdminWriteResult.LIVE_LEASE,
            ),
        )
        val app = adminApp {
            this.journal = journal
            admin { }
        }
        try {
            runBlocking { app.start() }
            val accepted = app.client.post("/admin/runs/wf-1/kill")
            accepted.status.value shouldBe 202
            val body = Json.parseToJsonElement(accepted.bodyAsText()).jsonObject
            body["workflowId"]?.jsonPrimitive?.content shouldBe "wf-1"
            body["action"]?.jsonPrimitive?.content shouldBe "kill"
            body["status"]?.jsonPrimitive?.content shouldBe "accepted"

            app.client.post("/admin/runs/missing/kill").status.value shouldBe 404
            app.client.post("/admin/runs/wf-live/kill").status.value shouldBe 409
            journal.killed shouldBe listOf(WorkflowId("wf-1"), WorkflowId("missing"), WorkflowId("wf-live"))
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retry and kill return 501 when journal lacks AdminWriteOps") {
        val app = adminApp {
            journal = InMemoryJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val retry = app.client.post("/admin/runs/wf-1/retry")
            retry.status.value shouldBe 501
            Json.parseToJsonElement(retry.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain "AdminWriteOps"

            val kill = app.client.post("/admin/runs/wf-1/kill")
            kill.status.value shouldBe 501
            Json.parseToJsonElement(kill.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain "AdminWriteOps"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("custom basePath mounts write routes under that prefix") {
        val journal = StubWriteJournal(results = mutableMapOf(WorkflowId("wf-1") to AdminWriteResult.ACCEPTED))
        val app = adminApp {
            this.journal = journal
            admin { basePath = "/ops" }
        }
        try {
            runBlocking { app.start() }
            app.client.post("/ops/runs/wf-1/retry").status.value shouldBe 202
            app.client.post("/admin/runs/wf-1/retry").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }
})
