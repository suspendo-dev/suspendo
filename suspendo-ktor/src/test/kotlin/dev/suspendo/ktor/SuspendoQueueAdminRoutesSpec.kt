package dev.suspendo.ktor

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueJournal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.RunListing
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import dev.suspendo.test.InMemoryJournal
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration
import kotlin.time.Duration.Companion.seconds
import dev.suspendo.core.Suspendo as CoreSuspendo

/**
 * Queue operator admin routes (`GET {basePath}/queues`,
 * `GET {basePath}/queues/{queueName}/items`,
 * `POST {basePath}/queues/{queueName}/items/{itemId}/requeue`,
 * `POST {basePath}/queues/{queueName}/items/{itemId}/dead-letter`, issue #124):
 * 200 / 202 / 400 / 404 / 409 / 501 / limit default & cap.
 */
class SuspendoQueueAdminRoutesSpec : FunSpec({

    /**
     * Queue-capable journal whose [QueueJournal.claimNextItem] claims nothing:
     * the plugin-hosted queue poller (installed with `queues { ... }`) can scan
     * freely without ever moving a seeded item out of its status.
     */
    class NoClaimQueueJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
        Journal by delegate, RunListing by delegate, QueueJournal by delegate {
        @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
        override suspend fun claimNextItem(
            queueName: String,
            maxConcurrency: Int,
            workerId: String,
            leaseDuration: Duration,
            maxLaunchesPerSecond: Int?,
        ): QueueItemRecord? = null
    }

    /**
     * Delegating stub that records the `limit` every `listQueueItems` call received
     * (issue #136): pins that the route passes the RESOLVED limit down to the journal
     * instead of trimming an unbounded result with `take(limit)`.
     */
    class RecordingQueueJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
        Journal by delegate, RunListing by delegate, QueueJournal by delegate {
        @Suppress("LongParameterList") // overrides QueueJournal.claimNextItem
        override suspend fun claimNextItem(
            queueName: String,
            maxConcurrency: Int,
            workerId: String,
            leaseDuration: Duration,
            maxLaunchesPerSecond: Int?,
        ): QueueItemRecord? = null

        val receivedLimits = mutableListOf<Int?>()

        override suspend fun listQueueItems(
            queueName: String,
            status: QueueItemStatus?,
            limit: Int?,
        ): List<QueueItemRecord> {
            receivedLimits += limit
            return delegate.listQueueItems(queueName, status, limit)
        }
    }

    /** Journal without the [QueueJournal] capability — every queue admin route must answer 501. */
    class ListingOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
        Journal by delegate, RunListing by delegate

    /** Starts a Suspendo test app with `admin { ... }` enabled and runs [block] against it. */
    fun adminTest(configure: SuspendoConfig.() -> Unit, block: suspend TestApplication.() -> Unit) {
        val app = TestApplication { application { install(Suspendo) { configure() } } }
        try {
            runBlocking {
                app.start()
                app.block()
            }
        } finally {
            runBlocking { app.stop() }
        }
    }

    suspend fun seed(journal: Journal, queueName: String, vararg payloads: String): List<QueueItemId> =
        payloads.map { CoreSuspendo.enqueue(journal, queueName, it).shouldBeInstanceOf<EnqueueResult.Accepted>().itemId }

    test("GET queues lists registered specs with pending depth and dead counts") {
        val journal = NoClaimQueueJournal()
        runBlocking {
            val ids = seed(journal, "emails", "a", "b", "c")
            journal.deadLetterItem(ids[2])
        }

        adminTest({
            this.journal = journal
            admin { }
            queues {
                scanInterval = 60.seconds
                specs += QueueSpec<String>(name = "emails", maxConcurrency = 2) { }
                specs += QueueSpec<String>(name = "reports", maxConcurrency = 1) { }
            }
        }) {
            val resp = client.get("/admin/queues")
            resp.status.value shouldBe 200
            val queues = Json.parseToJsonElement(resp.bodyAsText()).jsonArray
            queues.size shouldBe 2
            val emails = queues[0].jsonObject
            emails["name"]?.jsonPrimitive?.content shouldBe "emails"
            emails["depth"]?.jsonPrimitive?.content shouldBe "2"
            emails["dead"]?.jsonPrimitive?.content shouldBe "1"
            val reports = queues[1].jsonObject
            reports["name"]?.jsonPrimitive?.content shouldBe "reports"
            reports["depth"]?.jsonPrimitive?.content shouldBe "0"
            reports["dead"]?.jsonPrimitive?.content shouldBe "0"
        }
    }

    test("GET queues returns an empty list when no queues block is configured") {
        adminTest({ journal = InMemoryJournal(); admin { } }) {
            val resp = client.get("/admin/queues")
            resp.status.value shouldBe 200
            Json.parseToJsonElement(resp.bodyAsText()).jsonArray.size shouldBe 0
        }
    }

    test("POST pause and resume map 202, flag the listing, and refuse unknown queues with 404 (issue #291)") {
        val journal = NoClaimQueueJournal()
        runBlocking { seed(journal, "emails", "a") }

        adminTest({
            this.journal = journal
            admin { }
            queues {
                scanInterval = 60.seconds
                specs += QueueSpec<String>(name = "emails", maxConcurrency = 2) { }
            }
        }) {
            // the listing starts not-paused
            val before = client.get("/admin/queues")
            before.status.value shouldBe 200
            Json.parseToJsonElement(before.bodyAsText()).jsonArray
                .single { it.jsonObject["name"]?.jsonPrimitive?.content == "emails" }
                .jsonObject["paused"]?.jsonPrimitive?.content shouldBe "false"

            // pause: accepted, and the flag shows on the next listing
            val paused = client.post("/admin/queues/emails/pause")
            paused.status.value shouldBe 202
            val pausedBody = Json.parseToJsonElement(paused.bodyAsText()).jsonObject
            pausedBody["queueName"]?.jsonPrimitive?.content shouldBe "emails"
            pausedBody["action"]?.jsonPrimitive?.content shouldBe "pause"
            pausedBody["status"]?.jsonPrimitive?.content shouldBe "paused"
            runBlocking { journal.isQueuePaused("emails") } shouldBe true

            val during = client.get("/admin/queues")
            Json.parseToJsonElement(during.bodyAsText()).jsonArray
                .single { it.jsonObject["name"]?.jsonPrimitive?.content == "emails" }
                .jsonObject["paused"]?.jsonPrimitive?.content shouldBe "true"

            // pausing an already-paused queue is an idempotent 202 (no conflict arm)
            client.post("/admin/queues/emails/pause").status.value shouldBe 202

            // resume: accepted, the flag clears
            val resumed = client.post("/admin/queues/emails/resume")
            resumed.status.value shouldBe 202
            Json.parseToJsonElement(resumed.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe "active"
            runBlocking { journal.isQueuePaused("emails") } shouldBe false

            // unregistered queue: refused before the journal is consulted (the listing's rule)
            val unregistered = client.post("/admin/queues/nope/pause")
            unregistered.status.value shouldBe 404
            Json.parseToJsonElement(unregistered.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "no queue 'nope' registered on this host"
            client.post("/admin/queues/nope/resume").status.value shouldBe 404
        }
    }

    test("GET queue items lists bounded items, filters by status, and refuses unknown queue, bad status, bad limit") {
        val journal = NoClaimQueueJournal()
        val ids = runBlocking { seed(journal, "emails", "hello", "welcome") }
        runBlocking { journal.failItem(ids[1]) }
        runBlocking { repeat(505) { index -> CoreSuspendo.enqueue(journal, "emails", "p$index") } }

        adminTest({
            this.journal = journal
            admin { }
            queues {
                scanInterval = 60.seconds
                specs += QueueSpec<String>(name = "emails", maxConcurrency = 2) { }
            }
        }) {
            val all = client.get("/admin/queues/emails/items")
            all.status.value shouldBe 200
            val items = Json.parseToJsonElement(all.bodyAsText()).jsonArray
            items.size shouldBe 50 // default limit
            val first = items[0].jsonObject
            first["itemId"]?.jsonPrimitive?.content shouldBe ids[0].value.toString()
            first["queueName"]?.jsonPrimitive?.content shouldBe "emails"
            first["workflowId"]?.jsonPrimitive?.content shouldBe "queue:emails:${ids[0].value}"
            first["payload"]?.jsonPrimitive?.content shouldBe "\"hello\"" // payloads are stored JSON-encoded
            first["status"]?.jsonPrimitive?.content shouldBe "PENDING"
            first["attempts"]?.jsonPrimitive?.content shouldBe "0"
            first["enqueuedAt"]?.jsonPrimitive?.content shouldContain "T"
            items.any { it.jsonObject["itemId"]?.jsonPrimitive?.content == ids[1].value.toString() &&
                it.jsonObject["status"]?.jsonPrimitive?.content == "FAILED" } shouldBe true

            val failed = client.get("/admin/queues/emails/items?status=FAILED")
            failed.status.value shouldBe 200
            val failedItems = Json.parseToJsonElement(failed.bodyAsText()).jsonArray
            failedItems.size shouldBe 1
            failedItems[0].jsonObject["itemId"]?.jsonPrimitive?.content shouldBe ids[1].value.toString()

            val capped = client.get("/admin/queues/emails/items?limit=505")
            capped.status.value shouldBe 200
            Json.parseToJsonElement(capped.bodyAsText()).jsonArray.size shouldBe 500 // 507 items, capped at 500

            val small = client.get("/admin/queues/emails/items?limit=2")
            Json.parseToJsonElement(small.bodyAsText()).jsonArray.size shouldBe 2

            val badStatus = client.get("/admin/queues/emails/items?status=BOGUS")
            badStatus.status.value shouldBe 400
            Json.parseToJsonElement(badStatus.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "invalid status 'BOGUS'"

            val badLimit = client.get("/admin/queues/emails/items?limit=abc")
            badLimit.status.value shouldBe 400
            Json.parseToJsonElement(badLimit.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "invalid limit 'abc'"
            client.get("/admin/queues/emails/items?limit=0").status.value shouldBe 400

            val unknown = client.get("/admin/queues/nope/items")
            unknown.status.value shouldBe 404
            Json.parseToJsonElement(unknown.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "no queue 'nope'"
        }
    }

    test("GET queue items passes the resolved limit to the journal instead of trimming an unbounded result") {
        val journal = RecordingQueueJournal()
        runBlocking { repeat(3) { index -> CoreSuspendo.enqueue(journal, "emails", "p$index") } }

        adminTest({
            this.journal = journal
            admin { }
            queues {
                scanInterval = 60.seconds
                specs += QueueSpec<String>(name = "emails", maxConcurrency = 2) { }
            }
        }) {
            client.get("/admin/queues/emails/items") // no limit param -> the default 50
            client.get("/admin/queues/emails/items?limit=2")
            client.get("/admin/queues/emails/items?limit=9999") // capped at 500 before it reaches the journal
            journal.receivedLimits shouldBe listOf(50, 2, 500)
        }
    }

    test("POST requeue and dead-letter map 202, 404 NOT_FOUND, 409 refused state, and 400 on an invalid id") {
        val journal = InMemoryJournal()
        // claimNextItem adopts the oldest PENDING item — enqueued first, it is the one
        // claimed and left RUNNING with a live lease
        val claimed = runBlocking {
            val claimed = seed(journal, "emails", "stuck").single()
            journal.claimNextItem("emails", 1, "worker-1", Duration.ofMinutes(1))
            claimed
        }
        val requeueable = runBlocking {
            val requeueable = seed(journal, "emails", "dead-job").single()
            journal.deadLetterItem(requeueable)
            requeueable
        }
        val failed = runBlocking {
            val failed = seed(journal, "emails", "failed-job").single()
            journal.failItem(failed)
            failed
        }
        val pending = runBlocking { seed(journal, "emails", "pending-job").single() }

        adminTest({ this.journal = journal; admin { } }) {
            val requeued = client.post("/admin/queues/emails/items/$requeueable/requeue")
            requeued.status.value shouldBe 202
            Json.parseToJsonElement(requeued.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe
                "requeued"
            runBlocking { journal.getQueueItem(requeueable)?.status } shouldBe QueueItemStatus.PENDING
            // Now PENDING — not a requeueable terminal state -> 409
            client.post("/admin/queues/emails/items/$requeueable/requeue").status.value shouldBe 409

            // FAILED is in the no-op set of deadLetterItem -> the route refuses with 409
            client.post("/admin/queues/emails/items/$failed/dead-letter").status.value shouldBe 409

            val failedRequeued = client.post("/admin/queues/emails/items/$failed/requeue")
            failedRequeued.status.value shouldBe 202
            runBlocking { journal.getQueueItem(failed)?.status } shouldBe QueueItemStatus.PENDING

            client.post("/admin/queues/emails/items/999999/requeue").status.value shouldBe 404
            client.post("/admin/queues/emails/items/abc/requeue").status.value shouldBe 400
            client.post("/admin/queues/emails/items/0/requeue").status.value shouldBe 400

            val deadLettered = client.post("/admin/queues/emails/items/$claimed/dead-letter")
            deadLettered.status.value shouldBe 202
            Json.parseToJsonElement(deadLettered.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content shouldBe
                "dead"
            runBlocking { journal.getQueueItem(claimed)?.status } shouldBe QueueItemStatus.DEAD
            // deadLetterItem is a documented no-op on already-terminal items -> the route refuses with 409
            client.post("/admin/queues/emails/items/$claimed/dead-letter").status.value shouldBe 409

            val pendingLettered = client.post("/admin/queues/emails/items/$pending/dead-letter")
            pendingLettered.status.value shouldBe 202
            runBlocking { journal.getQueueItem(pending)?.status } shouldBe QueueItemStatus.DEAD
            client.post("/admin/queues/emails/items/$pending/dead-letter").status.value shouldBe 409

            client.post("/admin/queues/emails/items/999999/dead-letter").status.value shouldBe 404
            client.post("/admin/queues/emails/items/abc/dead-letter").status.value shouldBe 400
        }
    }

    test("all queue admin routes return 501 when journal lacks QueueJournal") {
        adminTest({ journal = ListingOnlyJournal(); admin { } }) {
            val list = client.get("/admin/queues")
            list.status.value shouldBe 501
            Json.parseToJsonElement(list.bodyAsText()).jsonObject["error"]?.jsonPrimitive?.content shouldContain
                "QueueJournal"

            client.get("/admin/queues/emails/items").status.value shouldBe 501
            client.post("/admin/queues/emails/items/1/requeue").status.value shouldBe 501
            client.post("/admin/queues/emails/items/1/dead-letter").status.value shouldBe 501
            client.post("/admin/queues/emails/pause").status.value shouldBe 501
            client.post("/admin/queues/emails/resume").status.value shouldBe 501
        }
    }
})
