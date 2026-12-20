package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.time.Duration

/** A journal with the admin listing capability but no `RetentionOps` — the 501 case. */
private class ListingOnlyJournal(private val delegate: InMemoryJournal = InMemoryJournal()) :
    Journal by delegate, RunListing by delegate

/**
 * Retention admin routes (issue #120): the `GET {basePath}/retention/count` dry
 * run (counts, deletes nothing — asserted against the journal), the
 * `POST {basePath}/retention/prune` bounded one-shot prune (per-table counts,
 * `batchSize` honored and capped), `400` on invalid input, `501` on a journal
 * without `RetentionOps`, and the custom `basePath`.
 */
class SuspendoRetentionAdminRoutesSpec : FunSpec({

    fun adminApp(configure: SuspendoConfig.() -> Unit): TestApplication = TestApplication {
        application { install(Suspendo) { configure() } }
    }

    fun body(text: String) = Json.parseToJsonElement(text).jsonObject

    /** Two terminal runs: `wf-1` with two completed steps, `wf-2` with one. */
    fun seedPrunableRuns(journal: InMemoryJournal, clock: VirtualClock) {
        runBlocking {
            journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1"))
            journal.complete(StepRef(WorkflowId("wf-1"), "notify"), StepOutcome.Completed(null))
            journal.complete(StepRef(WorkflowId("wf-2"), "charge"), StepOutcome.Completed("2"))
            journal.markWorkflowCompleted(WorkflowId("wf-1"))
            journal.markWorkflowCompleted(WorkflowId("wf-2"))
            clock.advanceBy(Duration.ofHours(2)) // both headers are now 2h old
        }
    }

    test("GET retention/count returns the dry-run count and deletes nothing") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val resp = app.client.get("/admin/retention/count") { parameter("retention", "PT1H") }
            resp.status.value shouldBe 200
            body(resp.bodyAsText())["prunable"]?.jsonPrimitive?.content?.toInt() shouldBe 2
            // dry run: the same count still returns 2 and a manual prune still finds both runs
            runBlocking {
                journal.countPrunable(Duration.ofHours(1)) shouldBe 2
                journal.prune(Duration.ofHours(1), 100).prunedRuns shouldBe 2
            }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("GET retention/count refuses a missing, unparsable, or negative retention with 400") {
        val journal = InMemoryJournal()
        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val missing = app.client.get("/admin/retention/count")
            missing.status.value shouldBe 400
            body(missing.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "missing required query parameter"

            val unparsable = app.client.get("/admin/retention/count") { parameter("retention", "seven days") }
            unparsable.status.value shouldBe 400
            body(unparsable.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "invalid retention 'seven days'"

            val negative = app.client.get("/admin/retention/count") { parameter("retention", "PT-1H") }
            negative.status.value shouldBe 400
            body(negative.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "must not be negative"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retention/prune executes one bounded prune and reports per-table counts") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)
        // D21: event rows are run history with no lifecycle of their own — pruned with the run
        runBlocking { journal.publishEventRecord(WorkflowId("wf-1"), "progress", "\"1\"") }

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val resp = app.client.post("/admin/retention/prune") {
                parameter("retention", "PT1H")
                parameter("batchSize", "100")
            }
            resp.status.value shouldBe 200
            val counts = body(resp.bodyAsText())
            counts["prunedRuns"]?.jsonPrimitive?.content?.toInt() shouldBe 2
            counts["stepsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 3
            counts["timersDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 0
            counts["signalsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 0
            counts["signalWaitsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 0
            counts["sideEffectsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 0
            counts["queueItemsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 0
            counts["eventsDeleted"]?.jsonPrimitive?.content?.toInt() shouldBe 1 // the count the DTO used to drop
            runBlocking { journal.countPrunable(Duration.ofHours(1)) shouldBe 0 }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retention/prune is bounded: a small batchSize leaves the rest prunable") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val resp = app.client.post("/admin/retention/prune") {
                parameter("retention", "PT1H")
                parameter("batchSize", "1")
            }
            resp.status.value shouldBe 200
            body(resp.bodyAsText())["prunedRuns"]?.jsonPrimitive?.content?.toInt() shouldBe 1
            runBlocking { journal.countPrunable(Duration.ofHours(1)) shouldBe 1 }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retention/prune defaults batchSize and caps an oversized one") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)

        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val defaulted = app.client.post("/admin/retention/prune") { parameter("retention", "PT1H") }
            defaulted.status.value shouldBe 200

            val oversized = app.client.post("/admin/retention/prune") {
                parameter("retention", "PT1H")
                parameter("batchSize", "99999")
            }
            oversized.status.value shouldBe 200 // capped at RETENTION_PRUNE_MAX_BATCH_SIZE, not an error
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("POST retention/prune refuses an invalid retention or batchSize with 400") {
        val journal = InMemoryJournal()
        val app = adminApp { this.journal = journal; admin { } }
        try {
            runBlocking { app.start() }
            val badRetention = app.client.post("/admin/retention/prune") { parameter("retention", "nope") }
            badRetention.status.value shouldBe 400
            body(badRetention.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "invalid retention 'nope'"

            val zeroBatch = app.client.post("/admin/retention/prune") {
                parameter("retention", "PT1H")
                parameter("batchSize", "0")
            }
            zeroBatch.status.value shouldBe 400
            body(zeroBatch.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "invalid batchSize '0'"

            val textBatch = app.client.post("/admin/retention/prune") {
                parameter("retention", "PT1H")
                parameter("batchSize", "many")
            }
            textBatch.status.value shouldBe 400
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("retention routes answer 501 on a journal without RetentionOps") {
        val app = adminApp { journal = ListingOnlyJournal(); admin { } }
        try {
            runBlocking { app.start() }
            val count = app.client.get("/admin/retention/count") { parameter("retention", "PT1H") }
            count.status.value shouldBe HttpStatusCode.NotImplemented.value
            body(count.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "RetentionOps"

            val prune = app.client.post("/admin/retention/prune") { parameter("retention", "PT1H") }
            prune.status.value shouldBe HttpStatusCode.NotImplemented.value
            body(prune.bodyAsText())["error"]?.jsonPrimitive?.content shouldContain "RetentionOps"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("retention routes follow the configured basePath") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock)

        val app = adminApp { this.journal = journal; admin { basePath = "/ops" } }
        try {
            runBlocking { app.start() }
            val resp = app.client.get("/ops/retention/count") { parameter("retention", "PT1H") }
            resp.status.value shouldBe 200
            body(resp.bodyAsText())["prunable"]?.jsonPrimitive?.content?.toInt() shouldBe 2
        } finally {
            runBlocking { app.stop() }
        }
    }
})
