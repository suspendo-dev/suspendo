package dev.suspendo.console

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueSpec
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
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

/** The fixture queue names — the registered spec domain the pages bind to. */
private const val ORDERS = "orders"
private const val EMAILS = "emails"

/** The fixture spec domain — one spec with live items, one always empty. */
private val ordersSpec = QueueSpec<String>(name = ORDERS, maxConcurrency = 4) { }
private val emailsSpec = QueueSpec<String>(name = EMAILS, maxConcurrency = 4) { }

/** A console app whose journal is [journal] and whose registered spec domain is the fixture pair. */
private fun consoleApp(journal: Journal): TestApplication = TestApplication {
    application {
        install(SuspendoConsole) {
            this.journal = journal
            queueSpecs += ordersSpec
            queueSpecs += emailsSpec
        }
    }
}

/** Enqueues one PENDING item in the fixture queue (item ids are globally monotonic). */
private suspend fun InMemoryJournal.pendingItem(): QueueItemId {
    val result = enqueue(ORDERS, null)
    check(result is EnqueueResult.Accepted) { "the fixture enqueue must be accepted" }
    return result.itemId
}

/**
 * Posts one item action form and returns the redirect target's rendered body —
 * the flash lands there (the 303 itself is pinned, never followed silently).
 */
private suspend fun postAction(app: TestApplication, action: String, itemId: String): String {
    val redirected = app.client.submitForm(
        url = "/console/queues",
        formParameters = parameters {
            append("queue", ORDERS)
            append("itemId", itemId)
            append("action", action)
        },
    )
    redirected.status.value shouldBe 303
    return app.client.get(redirected.headers[HttpHeaders.Location]!!).bodyAsText()
}

/**
 * The console queues page (issue #300, design notes D25 slice 4): the spec
 * list's depth/dead counts, the items view's filter and backend-applied limit,
 * the requeue/dead-letter forms' outcomes and refusals, and the not-found and
 * capability-missing states.
 */
class ConsoleQueuesPageSpec : FunSpec({

    test("the spec list renders per-spec depth and dead counts and the nav link") {
        val journal = InMemoryJournal()
        runBlocking {
            repeat(3) { journal.pendingItem() }
            journal.deadLetterItem(journal.pendingItem()) // one DEAD item behind the dead count
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            val html = app.client.get("/console/queues").bodyAsText()
            html shouldContain "href=\"/console/queues\"" // the registry lists the page in the nav
            html shouldContain ">orders</a>"
            html shouldContain ">emails</a>"
            html shouldContain "<td>3</td>" // orders' pending depth
            html shouldContain "<td>1</td>" // orders' dead count
            html shouldContain "<td>0</td>" // emails' counts
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the items view applies the status filter and the backend-applied limit") {
        val journal = InMemoryJournal()
        runBlocking {
            repeat(5) { journal.pendingItem() } // ids 1..5 PENDING
            repeat(2) { journal.failItem(journal.pendingItem()) } // ids 6..7 FAILED
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            val limited = app.client.get("/console/queues?queue=orders&limit=3").bodyAsText()
            limited shouldContain "<td>1</td>" // the first rows of the listing order, applied in the backend
            limited shouldContain "<td>3</td>"
            limited shouldNotContain "<td>4</td>"
            limited shouldNotContain "<td>7</td>"
            limited shouldContain ">Dead-letter<" // PENDING rows offer the dead-letter form
            val failed = app.client.get("/console/queues?queue=orders&status=FAILED").bodyAsText()
            failed shouldContain "<td>6</td>"
            failed shouldNotContain "<td>1</td>"
            failed shouldContain ">Requeue<" // FAILED rows offer the requeue form
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("an unregistered queue and malformed query parameters render the refusal states") {
        val app = consoleApp(InMemoryJournal())
        try {
            runBlocking { app.start() }
            val notFound = app.client.get("/console/queues?queue=nope")
            notFound.status.value shouldBe 404
            notFound.bodyAsText() shouldContain "no queue 'nope' registered on this host"
            val badStatus = app.client.get("/console/queues?queue=orders&status=NOPE")
            badStatus.status.value shouldBe 400
            badStatus.bodyAsText() shouldContain "invalid status 'NOPE'"
            val badLimit = app.client.get("/console/queues?queue=orders&limit=0")
            badLimit.status.value shouldBe 400
            badLimit.bodyAsText() shouldContain "invalid limit '0'"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("requeue renders each typed outcome: requeued, not-found, not-terminal") {
        val journal = InMemoryJournal()
        runBlocking {
            journal.failItem(journal.pendingItem()) // id 1 FAILED — the applied case
            journal.pendingItem() // id 2 PENDING — the NOT_TERMINAL refusal's subject
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            postAction(app, "requeue", "1") shouldContain "queue item '1' requeued"
            journal.getQueueItem(QueueItemId(1L))?.status shouldBe QueueItemStatus.PENDING
            postAction(app, "requeue", "99") shouldContain "no queue item '99'"
            postAction(app, "requeue", "2")
                .shouldContain("queue item '2' is not in a requeueable terminal state (FAILED or DEAD)")
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("dead-letter renders each outcome: applied, the already-terminal no-op, not-found") {
        val journal = InMemoryJournal()
        runBlocking {
            journal.pendingItem() // id 1 PENDING — the applied case
            journal.deadLetterItem(journal.pendingItem()) // id 2 DEAD — the no-op refusal's subject
        }
        val app = consoleApp(journal)
        try {
            runBlocking { app.start() }
            postAction(app, "dead-letter", "1") shouldContain "queue item '1' dead-lettered"
            journal.getQueueItem(QueueItemId(1L))?.status shouldBe QueueItemStatus.DEAD
            postAction(app, "dead-letter", "2") shouldContain "queue item '2' is already DEAD — dead-letter is a no-op"
            postAction(app, "dead-letter", "99") shouldContain "no queue item '99'"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("without the QueueJournal capability the page hides from the nav and answers the 501-equivalent") {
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
        app.client.get("/console").bodyAsText() shouldNotContain "href=\"/console/queues\""
        val response = app.client.get("/console/queues")
        response.status.value shouldBe 501
        response.bodyAsText() shouldContain "dev.suspendo.core.QueueJournal"
    }
})
