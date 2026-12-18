package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.RunQuery
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.html.respondHtml
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlinx.html.h1

/**
 * The layout machinery the later console slices build on (issue #297): the
 * capability-aware page registry (nav hiding, the 501-equivalent notice), the
 * flash message, and the 303-redirect form helper. The page here is wired
 * directly — like the admin routes' 501 spec — because a synthetic page with
 * an optional capability is what the machinery is for.
 */
class ConsoleLayoutSpec : FunSpec({

    // A page the journal may or may not back, marked by its body text.
    val runsPage = ConsolePage(
        id = "runs",
        title = "Runs",
        path = "runs",
        requiredCapability = RunQuery::class,
        handle = { context ->
            respondHtml { consoleLayout(context) { h1 { +"runs body" } } }
        },
    )

    fun consoleApp(journal: Journal): TestApplication = TestApplication {
        application {
            suspendoConsoleRoutes(
                ConsoleContext(
                    basePath = "/console",
                    journal = journal,
                    pageSize = 50,
                    pages = listOf(runsPage) + defaultConsolePages,
                ),
            )
        }
    }

    test("the navigation hides a page whose capability the journal lacks") {
        val html = consoleApp(NoOpJournal).client.get("/console").bodyAsText()
        html shouldNotContain "href=\"/console/runs\""
        html shouldContain "Overview" // the always-available home stays
    }

    test("the navigation lists a page whose capability the journal provides") {
        // InMemoryJournal opts in to RunQuery (D24), so the page is shown.
        val html = consoleApp(InMemoryJournal()).client.get("/console").bodyAsText()
        html shouldContain "href=\"/console/runs\""
    }

    test("a page whose capability is missing answers the 501-equivalent notice") {
        val response = consoleApp(NoOpJournal).client.get("/console/runs")
        response.status.value shouldBe 501
        val html = response.bodyAsText()
        html shouldContain "Runs"
        html shouldContain "dev.suspendo.core.RunQuery"
    }

    test("a capability-present page renders through its handler") {
        val response = consoleApp(InMemoryJournal()).client.get("/console/runs")
        response.status.value shouldBe 200
        response.bodyAsText() shouldContain "runs body"
    }

    test("the flash message renders decoded, and only when the request carries one") {
        consoleApp(InMemoryJournal()).client.get("/console?flash=Kill%20requested").bodyAsText()
            .shouldContain("Kill requested")
        consoleApp(InMemoryJournal()).client.get("/console").bodyAsText()
            .shouldNotContain("class=\"flash\"")
    }

    test("form posts answer 303 pointing at the location with the flash attached") {
        val app = TestApplication {
            application {
                routing {
                    post("/console/runs/wf-1/kill") {
                        call.respondSeeOther("/console/runs/wf-1", flash = "Kill requested")
                    }
                    post("/console/runs/wf-2/kill") {
                        call.respondSeeOther("/console/runs/wf-2")
                    }
                }
            }
        }
        // the 303 itself is the assertion's subject — no redirect following
        val client = app.createClient { followRedirects = false }
        val redirected = client.post("/console/runs/wf-1/kill")
        redirected.status.value shouldBe 303
        redirected.headers[HttpHeaders.Location] shouldBe "/console/runs/wf-1?flash=Kill%20requested"
        val bare = client.post("/console/runs/wf-2/kill")
        bare.status.value shouldBe 303
        bare.headers[HttpHeaders.Location] shouldBe "/console/runs/wf-2"
        client.close()
    }
})
