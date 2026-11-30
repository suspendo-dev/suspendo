package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoSettings
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.function.Supplier
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner

class SuspendoAutoConfigurationSpec : FunSpec({

    // typed Supplier via the (String, Class, Supplier) overload — a bare
    // withBean(Class, Supplier { ... }) can resolve to the vararg
    // constructorArgs overload and silently drop the supplier (slice-1 lesson)
    val journalSupplier: Supplier<Journal> = Supplier { FakeJournal() }
    val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(SuspendoAutoConfiguration::class.java))

    test("no Journal bean — the autoconfiguration backs off entirely") {
        runner.run { context ->
            context.containsBean("suspendoLifecycle") shouldBe false
            context.containsBean("suspendoSettings") shouldBe false
            context.containsBean("suspendoHealth") shouldBe false
            context.containsBean("suspendoHealthIndicator") shouldBe false
            context.getBeanNamesForType(SuspendoLifecycle::class.java).isEmpty() shouldBe true
            context.getBeanNamesForType(SuspendoSettings::class.java).isEmpty() shouldBe true
            context.getBeanNamesForType(SuspendoProperties::class.java).isEmpty() shouldBe true
        }
    }

    test("Journal bean present — SmartLifecycle installed with default-bound settings") {
        runner.withBean("journal", Journal::class.java, journalSupplier).run { context ->
            val lifecycle = context.getBean(SuspendoLifecycle::class.java)
            lifecycle.isRunning() shouldBe true
            lifecycle.journal shouldBe context.getBean(Journal::class.java)
            // defaults match the @Value placeholders of SuspendoSettings
            context.getBean(SuspendoSettings::class.java).workers shouldBe 4
            context.getBean(SuspendoSettings::class.java).drainTimeoutMillis shouldBe 30000L
            context.getBean(SuspendoProperties::class.java).workers shouldBe 4
        }
    }

    test("properties override the defaults and reach the lifecycle") {
        runner
            .withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues(
                "suspendo.workers=7",
                "suspendo.drain-timeout-millis=1500",
            )
            .run { context ->
                context.getBean(SuspendoProperties::class.java).workers shouldBe 7
                context.getBean(SuspendoSettings::class.java).workers shouldBe 7
                context.getBean(SuspendoSettings::class.java).drainTimeoutMillis shouldBe 1500L
                context.getBean(SuspendoLifecycle::class.java).isRunning() shouldBe true
            }
    }

    test("an explicit SuspendoSettings bean wins over the autoconfigured one") {
        val settingsSupplier: Supplier<SuspendoSettings> =
            Supplier { SuspendoSettings(workers = 2, drainTimeoutMillis = 500) }
        runner
            .withBean("journal", Journal::class.java, journalSupplier)
            .withBean("suspendoSettings", SuspendoSettings::class.java, settingsSupplier)
            .run { context ->
                context.getBean(SuspendoSettings::class.java).workers shouldBe 2
                context.getBean(SuspendoSettings::class.java).drainTimeoutMillis shouldBe 500L
                // and the lifecycle still wires up against the user's settings
                context.getBean(SuspendoLifecycle::class.java).isRunning() shouldBe true
            }
    }
})
