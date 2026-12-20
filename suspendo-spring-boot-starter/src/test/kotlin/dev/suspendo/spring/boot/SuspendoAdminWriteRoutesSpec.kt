package dev.suspendo.spring.boot

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.suspendo.core.AdminWriteOps
import dev.suspendo.core.AdminWriteResult
import dev.suspendo.core.DEFAULT_PRUNE_BATCH_SIZE
import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.RequeueResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Duration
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
 * Serves one `POST` request against a [RouterFunction] the way the
 * application's dispatcher would (see [SuspendoAdminRoutesSpec]'s helper —
 * the write routes this spec exercises are all `POST`s).
 */
private val converters: MutableList<HttpMessageConverter<*>> = mutableListOf(MappingJackson2HttpMessageConverter())
private val json = ObjectMapper()

private fun post(
    router: RouterFunction<ServerResponse>,
    path: String,
    params: Map<String, String> = emptyMap(),
): MockHttpServletResponse {
    val servletRequest = MockHttpServletRequest("POST", path)
    params.forEach { (name, value) -> servletRequest.addParameter(name, value) }
    val request = ServerRequest.create(servletRequest, converters)
    val handler: HandlerFunction<ServerResponse> =
        router.route(request).orElseThrow { AssertionError("no route for POST $path") }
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
 * Testkit journals lack [AdminWriteOps] (verified against `suspendo-test`),
 * so the mappings are pinned against this test-scope fake over the real
 * [InMemoryJournal]: the scripted [AdminWriteResult]s drive the run write
 * mappings, and the recorded call lists pin which journal operations each
 * response actually made (the dead-letter pre-read guard in particular).
 */
private class WriteFakeJournal(
    val delegate: InMemoryJournal = InMemoryJournal(),
    private val results: MutableMap<WorkflowId, AdminWriteResult> = mutableMapOf(),
) : Journal by delegate, QueueJournal by delegate, RetentionOps by delegate, AdminWriteOps {

    val retried = mutableListOf<WorkflowId>()
    val killed = mutableListOf<WorkflowId>()
    val requeued = mutableListOf<QueueItemId>()
    val deadLettered = mutableListOf<QueueItemId>()
    val pruneCalls = mutableListOf<Pair<Duration, Int>>()

    override suspend fun retry(workflowId: WorkflowId): AdminWriteResult {
        retried += workflowId
        return results[workflowId] ?: AdminWriteResult.NOT_FOUND
    }

    override suspend fun kill(workflowId: WorkflowId): AdminWriteResult {
        killed += workflowId
        return results[workflowId] ?: AdminWriteResult.NOT_FOUND
    }

    override suspend fun requeueItem(itemId: QueueItemId): RequeueResult {
        requeued += itemId
        return delegate.requeueItem(itemId)
    }

    override suspend fun deadLetterItem(itemId: QueueItemId) {
        deadLettered += itemId
        delegate.deadLetterItem(itemId)
    }

    override suspend fun prune(retention: Duration, batchSize: Int): PruneResult {
        pruneCalls += retention to batchSize
        return delegate.prune(retention, batchSize)
    }
}

/**
 * The Boot admin write endpoints' behavior (issue #294): every write route
 * maps its journal outcome onto the exact HTTP status and JSON body of its
 * Ktor counterpart — 202 accepted with the echo DTO, 404 unknown, 409 the
 * refused state, 400 invalid input with the same message texts, 501 naming
 * the missing capability interface.
 */
class SuspendoAdminWriteRoutesSpec : FunSpec({

    fun router(journal: Journal, basePath: String = "/admin"): RouterFunction<ServerResponse> =
        SuspendoAdminWriteRoutes(basePath, journal).router()

    test("POST retry maps 202 accepted with the Ktor wire body, 404, and 409 live lease") {
        val journal = WriteFakeJournal(
            results = mutableMapOf(
                WorkflowId("wf-1") to AdminWriteResult.ACCEPTED,
                WorkflowId("wf-live") to AdminWriteResult.LIVE_LEASE,
            ),
        )
        val response = post(router(journal), "/admin/runs/wf-1/retry")
        response.status shouldBe 202
        val action = body(response)
        action["workflowId"].asText() shouldBe "wf-1"
        action["action"].asText() shouldBe "retry"
        action["status"].asText() shouldBe "accepted"
        journal.retried shouldBe listOf(WorkflowId("wf-1"))

        val missing = post(router(journal), "/admin/runs/missing/retry")
        missing.status shouldBe 404
        body(missing)["error"].asText() shouldBe "no run with workflow id 'missing'"

        val leased = post(router(journal), "/admin/runs/wf-live/retry")
        leased.status shouldBe 409
        body(leased)["error"].asText() shouldBe "run 'wf-live' currently holds a live lease"
    }

    test("POST kill maps 202, 404, and 409 live lease with the Ktor texts") {
        val journal = WriteFakeJournal(
            results = mutableMapOf(
                WorkflowId("wf-1") to AdminWriteResult.ACCEPTED,
                WorkflowId("wf-live") to AdminWriteResult.LIVE_LEASE,
            ),
        )
        val accepted = post(router(journal), "/admin/runs/wf-1/kill")
        accepted.status shouldBe 202
        val action = body(accepted)
        action["workflowId"].asText() shouldBe "wf-1"
        action["action"].asText() shouldBe "kill"
        action["status"].asText() shouldBe "accepted"

        post(router(journal), "/admin/runs/missing/kill").status shouldBe 404
        val conflict = post(router(journal), "/admin/runs/wf-live/kill")
        conflict.status shouldBe 409
        body(conflict)["error"].asText() shouldBe "run 'wf-live' currently holds a live lease"
        journal.killed shouldBe listOf(WorkflowId("wf-1"), WorkflowId("missing"), WorkflowId("wf-live"))
    }

    test("retry and kill answer 501 naming the AdminWriteOps capability on a journal without it") {
        val journal = InMemoryJournal() // the testkit journal implements no write capability
        val retry = post(router(journal), "/admin/runs/wf-1/retry")
        retry.status shouldBe 501
        body(retry)["error"].asText() shouldBe
            "journal does not implement the dev.suspendo.core.AdminWriteOps capability — " +
            "admin write operations are unavailable"
        val kill = post(router(journal), "/admin/runs/wf-1/kill")
        kill.status shouldBe 501
        body(kill)["error"].asText() shouldContain "dev.suspendo.core.AdminWriteOps"
    }

    test("POST requeue maps 202, 404, and 409 NOT_TERMINAL with the Ktor texts") {
        val delegate = InMemoryJournal()
        val journal = WriteFakeJournal(delegate)
        val dead = runBlocking {
            val dead = (delegate.enqueue("emails", "dead-job") as EnqueueResult.Accepted).itemId
            delegate.deadLetterItem(dead)
            dead
        }.value
        val requeued = post(router(journal), "/admin/queues/emails/items/$dead/requeue")
        requeued.status shouldBe 202
        val action = body(requeued)
        action["itemId"].asLong() shouldBe dead
        action["queueName"].asText() shouldBe "emails"
        action["action"].asText() shouldBe "requeue"
        action["status"].asText() shouldBe "requeued"
        runBlocking { delegate.getQueueItem(QueueItemId(dead))?.status } shouldBe QueueItemStatus.PENDING

        // Now PENDING — not a requeueable terminal state -> 409
        val pending = post(router(journal), "/admin/queues/emails/items/$dead/requeue")
        pending.status shouldBe 409
        body(pending)["error"].asText() shouldBe
            "queue item '$dead' is not in a requeueable terminal state (FAILED or DEAD)"

        val unknown = post(router(journal), "/admin/queues/emails/items/999999/requeue")
        unknown.status shouldBe 404
        body(unknown)["error"].asText() shouldBe "no queue item '999999'"
        journal.requeued shouldBe listOf(QueueItemId(dead), QueueItemId(dead), QueueItemId(999999L))
    }

    test("requeue and dead-letter refuse a non-positive-integer id with 400 before the journal is consulted") {
        val journal = WriteFakeJournal()
        listOf(
            "/admin/queues/emails/items/abc/requeue",
            "/admin/queues/emails/items/0/requeue",
            "/admin/queues/emails/items/-3/requeue",
            "/admin/queues/emails/items/abc/dead-letter",
            "/admin/queues/emails/items/0/dead-letter",
        ).forEach { path ->
            val response = post(router(journal), path)
            response.status shouldBe 400
            val raw = path.substringBeforeLast('/').substringAfterLast('/')
            body(response)["error"].asText() shouldBe
                "invalid queue item id '$raw' — expected a positive integer"
        }
        journal.requeued shouldBe emptyList()
        journal.deadLettered shouldBe emptyList()
    }

    test("POST dead-letter applies the write; the pre-read guard refuses already-terminal items with 409 BEFORE deadLetterItem") {
        val delegate = InMemoryJournal()
        val journal = WriteFakeJournal(delegate)
        val (live, done, dead) = runBlocking {
            val live = (delegate.enqueue("emails", "live") as EnqueueResult.Accepted).itemId
            val done = (delegate.enqueue("emails", "done") as EnqueueResult.Accepted).itemId
            val dead = (delegate.enqueue("emails", "dead") as EnqueueResult.Accepted).itemId
            delegate.completeItem(done)
            delegate.deadLetterItem(dead)
            Triple(live.value, done.value, dead.value)
        }
        val applied = post(router(journal), "/admin/queues/emails/items/$live/dead-letter")
        applied.status shouldBe 202
        val action = body(applied)
        action["itemId"].asLong() shouldBe live
        action["queueName"].asText() shouldBe "emails"
        action["action"].asText() shouldBe "dead-letter"
        action["status"].asText() shouldBe "dead"
        runBlocking { delegate.getQueueItem(QueueItemId(live))?.status } shouldBe QueueItemStatus.DEAD

        val completedGuard = post(router(journal), "/admin/queues/emails/items/$done/dead-letter")
        completedGuard.status shouldBe 409
        body(completedGuard)["error"].asText() shouldBe
            "queue item '$done' is already COMPLETED — dead-letter is a no-op"

        val deadGuard = post(router(journal), "/admin/queues/emails/items/$dead/dead-letter")
        deadGuard.status shouldBe 409
        body(deadGuard)["error"].asText() shouldBe
            "queue item '$dead' is already DEAD — dead-letter is a no-op"

        // FAILED is the third documented no-op state the guard refuses up-front.
        val failedItem = runBlocking {
            val item = (delegate.enqueue("emails", "broke") as EnqueueResult.Accepted).itemId
            delegate.failItem(item)
            item
        }.value
        val failedGuard = post(router(journal), "/admin/queues/emails/items/$failedItem/dead-letter")
        failedGuard.status shouldBe 409
        body(failedGuard)["error"].asText() shouldBe
            "queue item '$failedItem' is already FAILED — dead-letter is a no-op"

        val unknown = post(router(journal), "/admin/queues/emails/items/999999/dead-letter")
        unknown.status shouldBe 404
        body(unknown)["error"].asText() shouldBe "no queue item '999999'"

        // The 409s and the 404 were answered from the pre-read — the journal
        // write was attempted for the one live item only.
        journal.deadLettered shouldBe listOf(QueueItemId(live))
    }

    test("POST retention/prune runs one bounded prune with honest per-table counts") {
        val clock = VirtualClock()
        val delegate = InMemoryJournal(clock = clock)
        val journal = WriteFakeJournal(delegate)
        runBlocking {
            delegate.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            delegate.complete(StepRef(WorkflowId("wf-1"), "notify"), StepOutcome.Completed(null))
            delegate.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("2"))
            delegate.markWorkflowCompleted(WorkflowId("wf-1"))
            delegate.markWorkflowCompleted(WorkflowId("wf-2"))
            clock.advanceBy(Duration.ofHours(2)) // both headers are now 2h old
        }
        val response = post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H"))
        response.status shouldBe 200
        val counts = body(response)
        counts["prunedRuns"].asInt() shouldBe 2
        counts["stepsDeleted"].asInt() shouldBe 3
        counts["timersDeleted"].asInt() shouldBe 0
        counts["signalsDeleted"].asInt() shouldBe 0
        counts["signalWaitsDeleted"].asInt() shouldBe 0
        counts["sideEffectsDeleted"].asInt() shouldBe 0
        counts["queueItemsDeleted"].asInt() shouldBe 0
        counts["eventsDeleted"].asInt() shouldBe 0
        runBlocking { delegate.countPrunable(Duration.ofHours(1)) shouldBe 0 }
        // exactly one prune per request, the default batchSize passed down
        journal.pruneCalls shouldBe listOf(Duration.ofHours(1) to 100)
    }

    test("POST retention/prune passes an explicit batchSize down and caps an oversized one server-side") {
        val journal = WriteFakeJournal()
        post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H", "batchSize" to "7"))
        journal.pruneCalls shouldBe listOf(Duration.ofHours(1) to 7)
        post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H", "batchSize" to "99999"))
        journal.pruneCalls shouldBe listOf(Duration.ofHours(1) to 7, Duration.ofHours(1) to 1000)
        // a blank batchSize is the absent batchSize — the default, not a parse failure
        post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H", "batchSize" to ""))
        journal.pruneCalls.last() shouldBe (Duration.ofHours(1) to DEFAULT_PRUNE_BATCH_SIZE)
    }

    test("the capability-less journal answers requeue, dead-letter, and prune 501 naming the missing interface") {
        val journal = FakeJournal() // implements no queue or retention capability
        val requeue = post(router(journal), "/admin/queues/emails/items/1/requeue")
        requeue.status shouldBe 501
        body(requeue)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.QueueJournal — queue requeue is unavailable"
        val deadLetter = post(router(journal), "/admin/queues/emails/items/1/dead-letter")
        deadLetter.status shouldBe 501
        body(deadLetter)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.QueueJournal — queue dead-letter is unavailable"
        val prune = post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT168H"))
        prune.status shouldBe 501
        body(prune)["error"].asText() shouldBe
            "journal does not implement dev.suspendo.core.RetentionOps — retention prune is unavailable"
    }

    test("every write outcome renders JSON — status and content type on each path") {
        val delegate = InMemoryJournal()
        val journal = WriteFakeJournal(
            delegate,
            results = mutableMapOf(
                WorkflowId("wf-1") to AdminWriteResult.ACCEPTED,
                WorkflowId("wf-live") to AdminWriteResult.LIVE_LEASE,
            ),
        )
        val dead = runBlocking {
            val dead = (delegate.enqueue("emails", "dead-job") as EnqueueResult.Accepted).itemId
            delegate.deadLetterItem(dead)
            dead
        }.value
        post(router(journal), "/admin/runs/wf-1/kill").contentType shouldContain "application/json"
        post(router(journal), "/admin/runs/missing/kill").contentType shouldContain "application/json"
        post(router(journal), "/admin/runs/wf-live/retry").contentType shouldContain "application/json"
        post(router(journal), "/admin/queues/emails/items/$dead/requeue").contentType shouldContain "application/json"
        post(router(journal), "/admin/queues/emails/items/abc/requeue").contentType shouldContain "application/json"
        post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H"))
            .contentType shouldContain "application/json"
        post(router(FakeJournal()), "/admin/retention/prune", params = mapOf("retention" to "PT1H"))
            .contentType shouldContain "application/json"
    }

    test("POST retention/prune refuses invalid retention or batchSize with the Ktor texts before the journal") {
        val journal = WriteFakeJournal()
        val missing = post(router(journal), "/admin/retention/prune")
        missing.status shouldBe 400
        body(missing)["error"].asText().shouldContain("missing required query parameter")

        val unparsable = post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "nope"))
        unparsable.status shouldBe 400
        body(unparsable)["error"].asText().shouldContain("invalid retention 'nope'")

        val negative = post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT-1H"))
        negative.status shouldBe 400
        body(negative)["error"].asText() shouldBe "invalid retention 'PT-1H' — must not be negative"

        val zeroBatch = post(router(journal), "/admin/retention/prune", params = mapOf("retention" to "PT1H", "batchSize" to "0"))
        zeroBatch.status shouldBe 400
        body(zeroBatch)["error"].asText() shouldBe "invalid batchSize '0' — expected a positive integer"

        val textBatch = post(
            router(journal),
            "/admin/retention/prune",
            params = mapOf("retention" to "PT1H", "batchSize" to "many"),
        )
        textBatch.status shouldBe 400
        body(textBatch)["error"].asText() shouldBe "invalid batchSize 'many' — expected a positive integer"

        journal.pruneCalls shouldBe emptyList()
    }

    test("the write routes follow the configured basePath; mounts beyond it answer nothing") {
        val journal = WriteFakeJournal(results = mutableMapOf(WorkflowId("wf-1") to AdminWriteResult.ACCEPTED))
        post(router(journal, basePath = "/ops"), "/ops/runs/wf-1/retry").status shouldBe 202
        shouldThrow<AssertionError> {
            post(router(journal, basePath = "/ops"), "/admin/runs/wf-1/retry")
        }
        shouldThrow<AssertionError> {
            post(router(journal), "/ops/retention/prune")
        }
    }
})
