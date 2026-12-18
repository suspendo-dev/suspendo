package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.http.converter.HttpMessageConverter
import org.springframework.http.converter.json.MappingJackson2HttpMessageConverter
import org.springframework.mock.web.MockHttpServletRequest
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

    test("no Journal bean — the admin autoconfiguration backs off entirely") {
        runner.withPropertyValues("suspendo.admin.enabled=true").run { context ->
            context.containsBean("suspendoAdminRouter") shouldBe false
            context.getBeanNamesForType(RouterFunction::class.java).isEmpty() shouldBe true
        }
    }
})
