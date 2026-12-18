package dev.suspendo.spring.boot

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RunQuery
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Duration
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
 * dispatcher would: builds the functional-MVC [ServerRequest] over
 * spring-test's mock servlet request, matches the router, and renders the
 * chosen [ServerResponse] through the Jackson converter a Boot app's
 * functional MVC would pick up.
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
 * The Boot admin endpoints' behavior (issue #293): all six GET routes answer
 * the Ktor routes' wire shapes and status codes — 200 on success, 404
 * unknown, 400 invalid parameters with the same message texts, 501 naming
 * the missing capability interface.
 */
class SuspendoAdminRoutesSpec : FunSpec({

    fun router(
        journal: Journal,
        basePath: String = "/admin",
        queueSpecs: List<QueueSpec<*>> = listOf(QueueSpec<String>(name = "emails", maxConcurrency = 2) { }),
    ): RouterFunction<ServerResponse> = SuspendoAdminRoutes(basePath, journal, queueSpecs).router()

    test("GET runs lists run summaries in the Ktor wire shape") {
        val journal = InMemoryJournal()
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("""{"n":1}"""))
            journal.fail(StepRef(WorkflowId("wf-2"), "notify"), StepOutcome.Failed("smtp down", retryable = false))
        }
        val response = serve(router(journal), "/admin/runs")
        response.status shouldBe 200
        val runs = body(response)
        runs.size() shouldBe 2
        runs[0]["workflowId"].asText() shouldBe "wf-1"
        runs[0]["statusCounts"]["COMPLETED"].asInt() shouldBe 1
        runs[0]["lastActivityAt"].isNull shouldBe true
        runs[0]["leasedBy"].isNull shouldBe true
        runs[0]["leaseUntil"].isNull shouldBe true
        runs[1]["workflowId"].asText() shouldBe "wf-2"
        runs[1]["statusCounts"]["FAILED"].asInt() shouldBe 1
    }

    test("GET runs/{workflowId} returns the run; an unknown id is 404 with the Ktor reason") {
        val journal = InMemoryJournal()
        runBlocking { journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed(null)) }
        val found = serve(router(journal), "/admin/runs/wf-1")
        found.status shouldBe 200
        body(found)["workflowId"].asText() shouldBe "wf-1"
        val missing = serve(router(journal), "/admin/runs/nope")
        missing.status shouldBe 404
        body(missing)["error"].asText() shouldBe "no run with workflow id 'nope'"
    }

    test("GET snapshot serves the header, steps, pending timer, and open wait; never-started is 404") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-midflight")
        runBlocking {
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"amount":42}"""))
            journal.markRunning(StepRef(wf, "notify"))
            journal.scheduleTimer(TimerRecord(TimerRef(wf, "remind"), Instant.EPOCH, TimerStatus.SCHEDULED))
            journal.resolveOrRegisterWait(
                SignalWaitRef(wf, "approval"),
                "approve",
                Instant.parse("2100-01-01T00:00:00Z"),
                Instant.EPOCH,
            )
        }
        val response = serve(router(journal), "/admin/runs/wf-midflight/snapshot")
        response.status shouldBe 200
        val snapshot = body(response)
        snapshot["workflowId"].asText() shouldBe "wf-midflight"
        snapshot["header"]["status"].asText() shouldBe "RUNNING"
        snapshot["header"]["updatedAt"].asText() shouldContain "T"
        snapshot["header"]["fence"].asLong() shouldBe 0L
        snapshot["steps"][0]["name"].asText() shouldBe "charge"
        snapshot["steps"][0]["status"].asText() shouldBe "COMPLETED"
        snapshot["steps"][0]["updatedAt"].isNull shouldBe true
        snapshot["pendingTimers"][0]["name"].asText() shouldBe "remind"
        snapshot["pendingTimers"][0]["dueAt"].asText() shouldBe "1970-01-01T00:00:00Z"
        snapshot["openWaits"][0]["name"].asText() shouldBe "approval"
        snapshot["openWaits"][0]["signalName"].asText() shouldBe "approve"
        snapshot["openWaits"][0]["deadline"].asText() shouldBe "2100-01-01T00:00:00Z"
        val missing = serve(router(journal), "/admin/runs/nope/snapshot")
        missing.status shouldBe 404
        body(missing)["error"].asText() shouldBe "no run with workflow id 'nope'"
    }

    test("a headerless run with step rows snapshots a null header; a terminal run its verdict") {
        val journal = InMemoryJournal()
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-legacy"), "legacy"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-terminal"), "charge"), StepOutcome.Completed("42"))
            journal.markWorkflowCompleted(WorkflowId("wf-terminal"))
        }
        val legacy = serve(router(journal), "/admin/runs/wf-legacy/snapshot")
        legacy.status shouldBe 200
        body(legacy)["header"].isNull shouldBe true
        body(legacy)["steps"].size() shouldBe 1
        val terminal = serve(router(journal), "/admin/runs/wf-terminal/snapshot")
        terminal.status shouldBe 200
        body(terminal)["header"]["status"].asText() shouldBe "COMPLETED"
        body(terminal)["pendingTimers"].size() shouldBe 0
    }

    test("GET queues lists registered specs with pending depth and dead counts") {
        val journal = InMemoryJournal()
        runBlocking {
            val ids = listOf("a", "b", "c").map { payload ->
                (journal.enqueue("emails", payload) as EnqueueResult.Accepted).itemId
            }
            journal.deadLetterItem(ids[2])
        }
        val response = serve(router(journal), "/admin/queues")
        response.status shouldBe 200
        val queues = body(response)
        queues.size() shouldBe 1
        queues[0]["name"].asText() shouldBe "emails"
        queues[0]["depth"].asLong() shouldBe 2L
        queues[0]["dead"].asLong() shouldBe 1L
    }

    test("GET queues/{name}/items lists bounded items and filters by status") {
        val journal = InMemoryJournal()
        runBlocking {
            repeat(3) { journal.enqueue("emails", "p$it") }
        }
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to "2")).let { response ->
            response.status shouldBe 200
            val items = body(response)
            items.size() shouldBe 2
            items[0]["itemId"].asLong() shouldBe 1L
            items[0]["queueName"].asText() shouldBe "emails"
            items[0]["workflowId"].asText() shouldContain "emails"
            items[0]["status"].asText() shouldBe "PENDING"
            items[0]["attempts"].asInt() shouldBe 0
        }
        serve(
            router(journal),
            "/admin/queues/emails/items",
            params = mapOf("status" to "COMPLETED", "limit" to "10"),
        ).let { response ->
            response.status shouldBe 200
            body(response).size() shouldBe 0
        }
    }

    test("GET queues/{name}/items passes the resolved limit into listQueueItems — never take()") {
        class RecordingQueueJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, QueueJournal by delegate {

            val receivedLimits = mutableListOf<Int>()

            override suspend fun listQueueItems(
                queueName: String,
                status: QueueItemStatus?,
                limit: Int?,
            ): List<QueueItemRecord> {
                receivedLimits += requireNotNull(limit) { "the route must resolve the limit" }
                return delegate.listQueueItems(queueName, status, limit)
            }
        }
        val journal = RecordingQueueJournal()
        runBlocking { repeat(3) { journal.enqueue("emails", "p$it") } }
        serve(router(journal), "/admin/queues/emails/items")
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to "2"))
        serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to "700"))
        journal.receivedLimits shouldBe listOf(50, 2, 500)
    }

    test("GET queues/{name}/items refuses an unknown queue and invalid status/limit with the Ktor texts") {
        val journal = InMemoryJournal()
        val unknownQueue = serve(router(journal), "/admin/queues/nope/items")
        unknownQueue.status shouldBe 404
        body(unknownQueue)["error"].asText() shouldBe "no queue 'nope' registered on this host"

        val badStatus = serve(router(journal), "/admin/queues/emails/items", params = mapOf("status" to "WEIRD"))
        badStatus.status shouldBe 400
        body(badStatus)["error"].asText() shouldBe
            "invalid status 'WEIRD' — expected one of ${QueueItemStatus.entries.joinToString()}"

        val badLimit = serve(router(journal), "/admin/queues/emails/items", params = mapOf("limit" to "zero"))
        badLimit.status shouldBe 400
        body(badLimit)["error"].asText() shouldBe "invalid limit 'zero' — expected a positive integer"
    }

    test("GET retention/count returns the dry-run count and deletes nothing") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("2"))
            journal.markWorkflowCompleted(WorkflowId("wf-1"))
            journal.markWorkflowCompleted(WorkflowId("wf-2"))
            clock.advanceBy(Duration.ofHours(2))
        }
        val response = serve(router(journal), "/admin/retention/count", params = mapOf("retention" to "PT1H"))
        response.status shouldBe 200
        body(response)["prunable"].asInt() shouldBe 2
        runBlocking { journal.countPrunable(Duration.ofHours(1)) shouldBe 2 }
    }

    test("GET retention/count refuses a missing, unparsable, or negative retention with the Ktor texts") {
        val journal = InMemoryJournal()
        val missing = serve(router(journal), "/admin/retention/count")
        missing.status shouldBe 400
        body(missing)["error"].asText().shouldContain("missing required query parameter")

        val unparsable = serve(
            router(journal),
            "/admin/retention/count",
            params = mapOf("retention" to "seven days"),
        )
        unparsable.status shouldBe 400
        body(unparsable)["error"].asText().shouldContain("invalid retention 'seven days'")

        val negative = serve(
            router(journal),
            "/admin/retention/count",
            params = mapOf("retention" to "PT-1H"),
        )
        negative.status shouldBe 400
        body(negative)["error"].asText() shouldBe "invalid retention 'PT-1H' — must not be negative"
    }

    test("a journal with RunQuery but no RunListing answers the listing 501 while the snapshot serves") {
        class SnapshotOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
            Journal by delegate, RunQuery by delegate
        val journal = SnapshotOnlyJournal()
        runBlocking { journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed(null)) }
        val listing = serve(router(journal, queueSpecs = emptyList()), "/admin/runs")
        listing.status shouldBe 501
        body(listing)["error"].asText() shouldBe
            "journal does not implement the dev.suspendo.core.RunListing capability — run listing is unavailable"
        serve(router(journal, queueSpecs = emptyList()), "/admin/runs/wf-1").status shouldBe 501
        val snapshot = serve(router(journal, queueSpecs = emptyList()), "/admin/runs/wf-1/snapshot")
        snapshot.status shouldBe 200
        body(snapshot)["workflowId"].asText() shouldBe "wf-1"
    }

    test("capability-less journals answer 501 naming the missing interface") {
        val journal = FakeJournal()
        val runs = serve(router(journal, queueSpecs = emptyList()), "/admin/runs")
        runs.status shouldBe 501
        body(runs)["error"].asText() shouldContain "dev.suspendo.core.RunListing"
        val snapshot = serve(router(journal, queueSpecs = emptyList()), "/admin/runs/wf-1/snapshot")
        snapshot.status shouldBe 501
        body(snapshot)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.RunQuery — run snapshot is unavailable"
        val queues = serve(router(journal, queueSpecs = emptyList()), "/admin/queues")
        queues.status shouldBe 501
        body(queues)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.QueueJournal — queue listing is unavailable"
        val items = serve(router(journal), "/admin/queues/emails/items")
        items.status shouldBe 501
        body(items)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.QueueJournal — queue item listing is unavailable"
        val retention = serve(router(journal, queueSpecs = emptyList()), "/admin/retention/count")
        retention.status shouldBe 501
        body(retention)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.RetentionOps — retention count is unavailable"
    }

    test("the router follows the configured basePath; mounts beyond it answer nothing") {
        val journal = InMemoryJournal()
        serve(router(journal, basePath = "/ops"), "/ops/runs").status shouldBe 200
        shouldThrow<AssertionError> { serve(router(journal, basePath = "/ops"), "/admin/runs") }
    }
})
