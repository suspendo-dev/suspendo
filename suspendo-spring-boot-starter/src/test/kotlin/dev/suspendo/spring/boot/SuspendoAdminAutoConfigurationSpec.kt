package dev.suspendo.spring.boot

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import dev.suspendo.core.Journal
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.spring.SuspendoQueueSpecs
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import kotlinx.coroutines.runBlocking
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
import org.springframework.mock.web.MockHttpServletResponse
import org.springframework.web.servlet.function.HandlerFunction
import org.springframework.web.servlet.function.RouterFunction
import org.springframework.web.servlet.function.ServerRequest
import org.springframework.web.servlet.function.ServerResponse

/** Route-matches one method/path against a router, the way the dispatcher would. */
private fun matches(router: RouterFunction<*>, method: String, path: String): Boolean {
    val converters: MutableList<HttpMessageConverter<*>> = mutableListOf(MappingJackson2HttpMessageConverter())
    val request = ServerRequest.create(MockHttpServletRequest(method, path), converters)
    return router.route(request).isPresent
}

/**
 * Serves one request against the autoconfigured router the way the
 * application's dispatcher would (the same rendering the route specs use —
 * here the router comes from the context bean, not from a hand-built
 * [SuspendoAdminRoutes]).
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

/** The [serve] twin for the write endpoints, which are all `POST`s. */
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

/**
 * The [SuspendoAdminAutoConfiguration] conditions (issue #293): disabled by
 * default, enabled only with `suspendo.admin.enabled=true` **and** a servlet
 * web stack on the classpath, and silent when either is absent — the
 * `SuspendoHealthIndicator` compileOnly + `@ConditionalOnClass` back-off
 * pattern applied to the admin endpoints.
 */
class SuspendoAdminAutoConfigurationSpec : FunSpec({

    val journalSupplier: Supplier<Journal> = Supplier { InMemoryJournal() }
    val runner = ApplicationContextRunner().withConfiguration(
        AutoConfigurations.of(SuspendoAutoConfiguration::class.java, SuspendoAdminAutoConfiguration::class.java),
    )

    test("admin endpoints are disabled by default — no router bean is registered") {
        runner.withBean("journal", Journal::class.java, journalSupplier).run { context ->
            val properties = context.getBean(SuspendoProperties::class.java)
            properties.admin.enabled shouldBe false
            properties.admin.basePath shouldBe "/admin"
            context.containsBean("suspendoAdminRouter") shouldBe false
            context.getBeanNamesForType(RouterFunction::class.java).isEmpty() shouldBe true
        }
    }

    test("suspendo.admin.enabled=true registers the read-only admin router") {
        runner.withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues("suspendo.admin.enabled=true")
            .run { context ->
                context.getBean(SuspendoProperties::class.java).admin.enabled shouldBe true
                context.getBean(RouterFunction::class.java) shouldBe context.getBean("suspendoAdminRouter")
            }
    }

    test("suspendo.admin.base-path binds over the /admin default") {
        runner.withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues("suspendo.admin.enabled=true", "suspendo.admin.base-path=/ops")
            .run { context ->
                context.getBean(SuspendoProperties::class.java).admin.basePath shouldBe "/ops"
            }
    }

    @Suppress("UNCHECKED_CAST")
    test("the enabled gate covers the write endpoints — the disabled context registers nothing that serves them") {
        val writePaths = listOf(
            "POST /admin/runs/wf-1/retry",
            "POST /admin/runs/wf-1/kill",
            "POST /admin/queues/emails/items/1/requeue",
            "POST /admin/queues/emails/items/1/dead-letter",
            "POST /admin/retention/prune",
        )
        runner.withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues("suspendo.admin.enabled=true")
            .run { context ->
                val router = context.getBean(RouterFunction::class.java) as RouterFunction<ServerResponse>
                writePaths.forEach { path ->
                    val (method, route) = path.split(" ", limit = 2)
                    matches(router, method, route) shouldBe true
                }
            }
        runner.withBean("journal", Journal::class.java, journalSupplier).run { context ->
            // no gate, no bean — the write endpoints exist only under the enabled gate
            context.getBeanNamesForType(RouterFunction::class.java).isEmpty() shouldBe true
        }
    }

    test("enabled without spring-webmvc on the classpath backs off silently") {
        runner.withClassLoader(FilteredClassLoader("org.springframework.web.servlet"))
            .withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues("suspendo.admin.enabled=true")
            .run { context ->
                context.startupFailure shouldBe null
                context.getBeanNamesForType(RouterFunction::class.java).isEmpty() shouldBe true
            }
    }

    test("the autoconfigured router serves reads and writes end to end") {
        val journal = InMemoryJournal()
        runBlocking { journal.complete(StepRef(WorkflowId("wf-1"), "charge"), StepOutcome.Completed("1")) }
        val seededJournal: Supplier<Journal> = Supplier { journal }
        val queueSpecs: Supplier<SuspendoQueueSpecs> =
            Supplier { SuspendoQueueSpecs(listOf(QueueSpec<String>(name = "emails", maxConcurrency = 2) { })) }
        runner.withBean("journal", Journal::class.java, seededJournal)
            .withBean(SuspendoQueueSpecs::class.java, queueSpecs)
            .withPropertyValues("suspendo.admin.enabled=true")
            .run { context ->
                val router = context.getBean(RouterFunction::class.java) as RouterFunction<ServerResponse>
                val runs = serve(router, "/admin/runs")
                runs.status shouldBe 200
                body(runs)[0]["workflowId"].asText() shouldBe "wf-1"
                val queues = serve(router, "/admin/queues")
                queues.status shouldBe 200
                body(queues)[0]["name"].asText() shouldBe "emails"
                body(queues)[0]["depth"].asLong() shouldBe 0L
                body(queues)[0]["dead"].asLong() shouldBe 0L
                val prune = post(router, "/admin/retention/prune", params = mapOf("retention" to "PT168H"))
                prune.status shouldBe 200
                body(prune)["prunedRuns"].asInt() shouldBe 0
            }
    }

    test("no Journal bean — the admin autoconfiguration backs off entirely") {
        runner.withPropertyValues("suspendo.admin.enabled=true").run { context ->
            context.containsBean("suspendoAdminRouter") shouldBe false
            context.getBeanNamesForType(RouterFunction::class.java).isEmpty() shouldBe true
        }
    }
})
