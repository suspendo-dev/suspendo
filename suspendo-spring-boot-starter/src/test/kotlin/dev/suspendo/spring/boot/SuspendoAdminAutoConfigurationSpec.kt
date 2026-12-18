package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.test.InMemoryJournal
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.FilteredClassLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.web.servlet.function.RouterFunction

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
