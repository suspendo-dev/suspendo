package dev.suspendo.ktor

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
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import java.time.Instant

/**
 * Side-effect admin routes (`GET {basePath}/side-effects/unknown` and
 * `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-complete|resolve-fail|allow-retry`):
 * 200 / 202 / 400 / 404 / 409 (already-resolved & live lease) / 501 / custom basePath.
 */
class SuspendoSideEffectAdminRoutesSpec : FunSpec({

    class ListingOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
        Journal by delegate, RunListing by delegate

    class LiveLeaseResolutionJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
        Journal by delegate, RunListing by delegate, SideEffectResolutionOps {
        override suspend fun listUnknownSideEffects(): List<SideEffectRecord> = delegate.listUnknownSideEffects()
        override suspend fun countUnknownSideEffects(): Int = delegate.countUnknownSideEffects()
        override suspend fun resolveCompleted(ref: StepRef, payload: String?): SideEffectResolutionResult =
            SideEffectResolutionResult.LIVE_LEASE
        override suspend fun resolveFailed(ref: StepRef, message: String?): SideEffectResolutionResult =
            SideEffectResolutionResult.LIVE_LEASE
        override suspend fun allowRetry(ref: StepRef): SideEffectResolutionResult =
            SideEffectResolutionResult.LIVE_LEASE
    }

    fun adminApp(configure: SuspendoConfig.() -> Unit): TestApplication = TestApplication {
        application { install(Suspendo) { configure() } }
    }

    test("GET unknown lists INTENT_RECORDED side effects with workflowId, name, idempotencyKey, createdAt, and age") {
        val clock = VirtualClock(Instant.now().minusSeconds(90))
        val journal = InMemoryJournal(clock = clock)
        runBlocking {
            journal.recordIntent(StepRef(WorkflowId("wf-1"), "charge"), "key-1")
            journal.recordIntent(StepRef(WorkflowId("wf-2"), "notify"), "key-2")
            journal.completeSideEffect(StepRef(WorkflowId("wf-2"), "notify"), """{"sent":true}""")
        }

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val resp = app.client.get("/admin/side-effects/unknown")
            resp.status.value shouldBe 200
            val items = Json.parseToJsonElement(resp.bodyAsText()).jsonArray
            items.size shouldBe 1
            val item = items.single().jsonObject
            item["workflowId"]?.jsonPrimitive?.content shouldBe "wf-1"
            item["name"]?.jsonPrimitive?.content shouldBe "charge"
            item["idempotencyKey"]?.jsonPrimitive?.content shouldBe "key-1"
            item["createdAt"]?.jsonPrimitive?.content shouldBe clock.now().toString()
            (Duration.parse(item["age"]!!.jsonPrimitive.content).seconds >= 85L) shouldBe true
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST resolve-complete, resolve-fail, and allow-retry map 202, 400, 404, and 409 already-resolved") {
        val journal = InMemoryJournal()
        val completeRef = StepRef(WorkflowId("wf-c"), "charge")
        val failRef = StepRef(WorkflowId("wf-f"), "notify")
        val retryRef = StepRef(WorkflowId("wf-r"), "ship")
        runBlocking {
            journal.recordIntent(completeRef, "key-c")
            journal.recordIntent(failRef, "key-f")
            journal.recordIntent(retryRef, "key-r")
        }

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }

            val badJson = app.client.post("/admin/side-effects/wf-c/charge/resolve-complete") {
                contentType(ContentType.Application.Json)
                setBody("{not-json")
            }
            badJson.status.value shouldBe 400

            val completed = app.client.post("/admin/side-effects/wf-c/charge/resolve-complete") {
                contentType(ContentType.Application.Json)
                setBody("""{"payload":"{\"id\":\"ch_1\"}"}""")
            }
            completed.status.value shouldBe 202
            Json.parseToJsonElement(completed.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe "completed"
            runBlocking { journal.lookupSideEffect(completeRef)?.payload } shouldBe """{"id":"ch_1"}"""

            // Already resolved -> 409 Conflict
            app.client.post("/admin/side-effects/wf-c/charge/resolve-complete").status.value shouldBe 409

            val failed = app.client.post("/admin/side-effects/wf-f/notify/resolve-fail") {
                contentType(ContentType.Application.Json)
                setBody("""{"message":"bounced"}""")
            }
            failed.status.value shouldBe 202
            Json.parseToJsonElement(failed.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe "failed"
            runBlocking { journal.lookupSideEffect(failRef)?.status } shouldBe SideEffectStatus.FAILED
            runBlocking { journal.lookupSideEffect(failRef)?.errorMessage } shouldBe "bounced"

            val retried = app.client.post("/admin/side-effects/wf-r/ship/allow-retry")
            retried.status.value shouldBe 202
            Json.parseToJsonElement(retried.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe "retry-allowed"
            runBlocking { journal.lookupSideEffect(retryRef).shouldBeNull() }

            // Unknown side effect -> 404 Not Found
            app.client.post("/admin/side-effects/wf-missing/charge/resolve-complete").status.value shouldBe 404
            app.client.post("/admin/side-effects/wf-missing/charge/resolve-fail").status.value shouldBe 404
            app.client.post("/admin/side-effects/wf-missing/charge/allow-retry").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST resolve endpoints return 409 on LIVE_LEASE and custom basePath mounts routes under prefix") {
        val app = adminApp {
            journal = LiveLeaseResolutionJournal()
            admin { basePath = "/ops" }
        }
        try {
            runBlocking { app.start() }
            val rc = app.client.post("/ops/side-effects/wf-1/charge/resolve-complete")
            rc.status.value shouldBe 409
            Json.parseToJsonElement(rc.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain "live lease"

            app.client.post("/ops/side-effects/wf-1/charge/resolve-fail").status.value shouldBe 409
            app.client.post("/ops/side-effects/wf-1/charge/allow-retry").status.value shouldBe 409
            app.client.get("/admin/side-effects/unknown").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("all side-effect admin routes return 501 when journal lacks SideEffectResolutionOps") {
        val app = adminApp {
            journal = ListingOnlyJournal()
            admin { }
        }
        try {
            runBlocking { app.start() }
            val list = app.client.get("/admin/side-effects/unknown")
            list.status.value shouldBe 501
            Json.parseToJsonElement(list.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "SideEffectResolutionOps"

            app.client.post("/admin/side-effects/wf-1/charge/resolve-complete").status.value shouldBe 501
            app.client.post("/admin/side-effects/wf-1/charge/resolve-fail").status.value shouldBe 501
            app.client.post("/admin/side-effects/wf-1/charge/allow-retry").status.value shouldBe 501
        } finally {
            runBlocking { app.stop() }
        }
    }
})
