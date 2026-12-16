package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.SchemaMismatchPolicy
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import kotlin.time.Duration.Companion.milliseconds
import org.springframework.context.annotation.AnnotationConfigApplicationContext
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.env.MapPropertySource

class SuspendoSpringContextSpec : FunSpec({

    test("context refresh starts the workers; context close drains them without leaks") {
        val journal = FakeJournal()
        // typed Supplier variables via the (String, Class, Supplier) overload:
        // a bare registerBean(Class, Supplier { ... }) resolves to the vararg
        // constructorArgs overload in Kotlin and Spring silently drops it
        val journalSupplier: Supplier<Journal> = Supplier { journal }
        val settingsSupplier: Supplier<SuspendoSettings> =
            Supplier { SuspendoSettings(workers = 2, drainTimeoutMillis = 1000) }
        val context = AnnotationConfigApplicationContext()
        context.registerBean("journal", Journal::class.java, journalSupplier)
        context.registerBean("suspendoSettings", SuspendoSettings::class.java, settingsSupplier)
        context.register(SuspendoSpringConfig::class.java)
        context.refresh()

        val lifecycle = context.getBean(SuspendoLifecycle::class.java)
        lifecycle.isRunning() shouldBe true
        lifecycle.journal shouldBe journal
        lifecycle.workerJobs().size shouldBe 2
        lifecycle.workerJobs().all { it.isActive } shouldBe true

        context.close()

        lifecycle.isRunning() shouldBe false
        // no leaked coroutines: the drain joined every worker
        lifecycle.workerJobs().all { it.isCompleted } shouldBe true
    }

    test("@Value placeholders bind SuspendoSettings from the environment") {
        val context = AnnotationConfigApplicationContext()
        context.environment.propertySources.addFirst(
            MapPropertySource(
                "test",
                mapOf<String, Any>(
                    "suspendo.workers" to 7,
                    "suspendo.drain-timeout-millis" to 500L,
                    "suspendo.schema-mismatch-policy" to "FAIL_FAST",
                ),
            ),
        )
        context.registerBean(SuspendoSettings::class.java, *emptyArray<Any>())
        context.refresh()

        val settings = context.getBean(SuspendoSettings::class.java)
        settings.workers shouldBe 7
        settings.drainTimeoutMillis shouldBe 500L
        settings.drainTimeout shouldBe 500.milliseconds
        settings.schemaMismatchPolicy shouldBe SchemaMismatchPolicy.FAIL_FAST

        context.close()
    }

    test("@Value placeholder defaults apply when the environment has no properties") {
        val context = AnnotationConfigApplicationContext()
        context.registerBean(SuspendoSettings::class.java, *emptyArray<Any>())
        context.refresh()

        val settings = context.getBean(SuspendoSettings::class.java)
        settings.workers shouldBe 4
        settings.drainTimeoutMillis shouldBe 30000L
        settings.schemaMismatchPolicy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE

        context.close()
    }

    test("an instance-supplier-registered SuspendoSettings keeps its values") {
        // regression: Kotlin propagated @Value to the backing fields, and
        // Spring's field injection overwrote supplier values with the
        // placeholder defaults — fixed with the @param: use-site target
        val settingsSupplier: Supplier<SuspendoSettings> =
            Supplier {
                SuspendoSettings(
                    workers = 2,
                    drainTimeoutMillis = 500,
                    schemaMismatchPolicy = SchemaMismatchPolicy.IGNORE,
                )
            }
        val context = AnnotationConfigApplicationContext()
        context.registerBean("suspendoSettings", SuspendoSettings::class.java, settingsSupplier)
        context.refresh()

        val settings = context.getBean(SuspendoSettings::class.java)
        settings.workers shouldBe 2
        settings.drainTimeoutMillis shouldBe 500L
        settings.schemaMismatchPolicy shouldBe SchemaMismatchPolicy.IGNORE

        context.close()
    }

    test("the config class wires the lifecycle bean next to an application config") {
        // the vararg-Class constructor already refreshes the context
        val context = AnnotationConfigApplicationContext(AppConfig::class.java, SuspendoSpringConfig::class.java)

        val lifecycle = context.getBean(SuspendoLifecycle::class.java)
        lifecycle.journal shouldBe context.getBean(Journal::class.java)
        lifecycle.isRunning() shouldBe true

        context.close()
        lifecycle.isRunning() shouldBe false
    }
})

/** A stand-in application configuration: journal + settings beans, no Boot. */
@Configuration(proxyBeanMethods = false)
internal class AppConfig {

    @Bean
    fun journal(): Journal = FakeJournal()

    @Bean
    fun suspendoSettings(): SuspendoSettings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000)
}
