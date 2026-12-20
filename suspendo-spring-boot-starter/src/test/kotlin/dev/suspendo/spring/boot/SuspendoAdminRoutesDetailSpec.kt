package dev.suspendo.spring.boot

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RunListFilter
import dev.suspendo.core.RunListing
import dev.suspendo.core.RunSummary
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import kotlinx.coroutines.runBlocking
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.servlet.function.HandlerFunction
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

/**
 * Serves one request against a [RouterFunction] the way the application's
 * dispatcher would (the same rendering [SuspendoAdminRoutesSpec] uses — this
 * companion spec exists because detekt caps a spec class' size, and the
 * details below keep the main spec within the cap).
 */
private val converters: MutableList<HttpMessageConverter<*>> = mutableListOf(MappingJackson2HttpMessageConverter())
private val json = ObjectMapper()

private fun serve(
    router: RouterFunction<ServerResponse>,
    path: String,
    params: Map<String, String> = emptyMap(),
): MockHttpServletResponse {
    val servletRequest = MockHttpServletRequest("GET", path)
    params.forEach { (name, value) -> servletRequest.addParameter(name, value) }
    val request = ServerRequest.create(servletRequest, converters)
    val handler: HandlerFunction<ServerResponse> =
        router.route(request).orElseThrow { AssertionError("no route for GET $path") }
    val response = MockHttpServletResponse()
    handler.handle(request).writeTo(
        servletRequest,
        response,
        object : ServerResponse.Context {
            override fun messageConverters(): MutableList<HttpMessageConverter<*>> = converters
        },
    )
    return response
}

private fun body(response: MockHttpServletResponse): JsonNode = json.readTree(response.contentAsString)

/**
 * The Boot admin read endpoints' wire and query-branch details (issue #293),
 * complementing [SuspendoAdminRoutesSpec]: the verbatim rendering of lease /
 * activity / failure-detail fields, the blank-parameter and boundary branches
 * of the item listing and the retention dry run, the status filter over mixed
 * items, and the JSON content type of every outcome.
 */
class SuspendoAdminRoutesDetailSpec : FunSpec({

    fun router(
        journal: Journal,
        basePath: String = "/admin",
        queueSpecs: List<QueueSpec<*>> = listOf(QueueSpec<String>(name = "emails", maxConcurrency = 2) { }),
    ): RouterFunction<ServerResponse> = SuspendoAdminRoutes(basePath, journal, queueSpecs).router()

    test("GET runs renders a leased run's lease and activity fields verbatim") {
        class LeasedRunListing(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, RunListing {

            override suspend fun runs(filter: RunListFilter): List<RunSummary> = listOf(
                RunSummary(
                    workflowId = WorkflowId("wf-lease"),
                    statusCounts = mapOf(StepStatus.RUNNING to 1, StepStatus.FAILED to 2),
                    lastActivityAt = Instant.parse("2026-12-20T10:15:30Z"),
                    leasedBy = "worker-7",
                    leaseUntil = Instant.parse("2026-12-20T10:45:30Z"),
                ),
            )
        }
        val response = serve(router(LeasedRunListing(), queueSpecs = emptyList()), "/admin/runs")
        response.status shouldBe 200
        val run = body(response)[0]
        run["workflowId"].asText() shouldBe "wf-lease"
        run["statusCounts"]["RUNNING"].asInt() shouldBe 1
        run["statusCounts"]["FAILED"].asInt() shouldBe 2
        run["lastActivityAt"].asText() shouldBe "2026-12-20T10:15:30Z"
        run["leasedBy"].asText() shouldBe "worker-7"
        run["leaseUntil"].asText() shouldBe "2026-12-20T10:45:30Z"
    }

    test("GET snapshot renders a failed row's attempt, retryable, and message verbatim") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-failed")
        runBlocking {
            journal.complete(StepRef(wf, "audit"), StepOutcome.Completed(null))
            journal.fail(StepRef(wf, "charge"), StepOutcome.Failed("smtp down", retryable = true, attempt = 3))
            journal.fail(StepRef(wf, "notify"), StepOutcome.Failed("wall timeout", retryable = false))
        }
        val response = serve(router(journal), "/admin/runs/wf-failed/snapshot")
        response.status shouldBe 200
        val steps = body(response)["steps"]
        steps.size() shouldBe 3
        steps[0]["name"].asText() shouldBe "audit"
        steps[0]["status"].asText() shouldBe "COMPLETED"
        steps[0]["attempt"].asInt() shouldBe 1
        steps[0]["retryable"].isNull shouldBe true
        steps[1]["name"].asText() shouldBe "charge"
        steps[1]["attempt"].asInt() shouldBe 3
        steps[1]["retryable"].asBoolean() shouldBe true
        steps[1]["errorMessage"].asText() shouldBe "smtp down"
        steps[1]["schemaHash"].isNull shouldBe true
        steps[2]["name"].asText() shouldBe "notify"
        steps[2]["retryable"].asBoolean() shouldBe false
        steps[2]["errorMessage"].asText() shouldBe "wall timeout"
    }

    test("a blank status or limit is treated as absent — all statuses, the default limit") {
        class RecordingQueueJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, QueueJournal by delegate {

            val queries = mutableListOf<Pair<QueueItemStatus?, Int>>()

            override suspend fun listQueueItems(
                queueName: String,
                status: QueueItemStatus?,
                limit: Int?,
            ): List<QueueItemRecord> {
                queries += status to requireNotNull(limit) { "the route must resolve the limit" }
                return delegate.listQueueItems(queueName, status, limit)
            }
        }
        val journal = RecordingQueueJournal()
        runBlocking { journal.enqueue("emails", "p1") }
        serve(
            router(journal),
            "/admin/queues/emails/items",
            params = mapOf("status" to "", "limit" to ""),
        ).status shouldBe 200
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("status" to "PENDING")).status shouldBe 200
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to "1")).status shouldBe 200
        journal.queries shouldBe listOf(
            null to QUEUE_ITEMS_DEFAULT_LIMIT,
            QueueItemStatus.PENDING to QUEUE_ITEMS_DEFAULT_LIMIT,
            null to 1,
        )
    }

    test("GET queues/{name}/items refuses a non-positive limit with the Ktor text") {
        val journal = InMemoryJournal()
        listOf("0", "-3").forEach { raw ->
            val response = serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to raw))
            response.status shouldBe 400
            body(response)["error"].asText() shouldBe "invalid limit '$raw' — expected a positive integer"
        }
    }

    test("GET queues/{name}/items filters mixed items down to exactly the requested status") {
        val journal = InMemoryJournal()
        runBlocking {
            repeat(2) { journal.enqueue("emails", "p$it") }
            val done = (journal.enqueue("emails", "done") as EnqueueResult.Accepted).itemId
            journal.completeItem(done)
            val boom = (journal.enqueue("emails", "boom") as EnqueueResult.Accepted).itemId
            journal.failItem(boom)
        }
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("status" to "PENDING")).let { response ->
            response.status shouldBe 200
            val items = body(response)
            items.size() shouldBe 2
            items[0]["status"].asText() shouldBe "PENDING"
            items[1]["status"].asText() shouldBe "PENDING"
        }
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("status" to "FAILED")).let { response ->
            response.status shouldBe 200
            val items = body(response)
            items.size() shouldBe 1
            items[0]["status"].asText() shouldBe "FAILED"
        }
    }

    test("GET retention/count treats a blank retention as missing") {
        val journal = InMemoryJournal()
        val response = serve(router(journal), "/admin/retention/count", params = mapOf("retention" to ""))
        response.status shouldBe 400
        body(response)["error"].asText() shouldBe
            "missing required query parameter 'retention' — an ISO-8601 duration, e.g. retention=PT168H"
    }

    test("every read outcome renders JSON — status and content type on each path") {
        val journal = InMemoryJournal()
        runBlocking { journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1")) }
        serve(router(journal), "/admin/runs").contentType shouldContain "application/json"
        serve(router(journal), "/admin/runs/wf-1").contentType shouldContain "application/json"
        serve(router(journal), "/admin/runs/wf-1/snapshot").contentType shouldContain "application/json"
        serve(router(journal), "/admin/queues").contentType shouldContain "application/json"
        serve(router(journal), "/admin/queues/emails/items").contentType shouldContain "application/json"
        serve(
            router(journal),
            "/admin/retention/count",
            params = mapOf("retention" to "PT1H"),
        ).contentType shouldContain "application/json"
        serve(router(journal), "/admin/runs/nope").contentType shouldContain "application/json"
        serve(
            router(journal),
            "/admin/queues/emails/items",
            params = mapOf("limit" to "zero"),
        ).contentType shouldContain "application/json"
        serve(router(FakeJournal(), queueSpecs = emptyList()), "/admin/runs").contentType shouldContain "application/json"
    }
})
