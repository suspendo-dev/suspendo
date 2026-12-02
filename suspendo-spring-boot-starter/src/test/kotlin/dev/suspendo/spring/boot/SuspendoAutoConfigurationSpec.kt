package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoPollers
import dev.suspendo.spring.SuspendoScheduleHandlers
import dev.suspendo.spring.SuspendoSettings
import dev.suspendo.spring.SuspendoSignalResumer
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.function.Supplier
import kotlin.time.Duration.Companion.seconds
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
                context.getBeanNamesForType(SchedulePoller::class.java).isEmpty() shouldBe true
                context.getBeanNamesForType(SignalPoller::class.java).isEmpty() shouldBe true
            }
    }

    test("schedule and signal pollers autoconfigure from hook beans, bind scan intervals, and isolate signal errors") {
        val wait = SignalWaitRecord(SignalWaitRef(WorkflowId("wf-1"), "ok"), "ok", null, SignalWaitStatus.WAITING)
        val boom = SignalWaitRecord(SignalWaitRef(WorkflowId("wf-boom"), "ok"), "ok", null, SignalWaitStatus.WAITING)
        val journal = PollerCapableFakeJournal(initialWaits = listOf(boom, wait))
        val resumed = CompletableDeferred<SignalWaitRecord>()
        val capableSupplier: Supplier<Journal> = Supplier { journal }
        val handlersSupplier: Supplier<SuspendoScheduleHandlers> = Supplier { SuspendoScheduleHandlers(emptyMap()) }
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { w ->
                if (w.ref.workflowId.value == "wf-boom") error("boom")
                resumed.complete(w)
            }
        }
        runner
            .withBean("journal", Journal::class.java, capableSupplier)
            .withBean("scheduleHandlers", SuspendoScheduleHandlers::class.java, handlersSupplier)
            .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
            .withPropertyValues(
                "suspendo.schedules.scan-interval-millis=60000",
                "suspendo.signals.scan-interval-millis=60000",
            )
            .run { context ->
                val props = context.getBean(SuspendoProperties::class.java)
                props.schedules.scanIntervalMillis shouldBe 60000L
                props.signals.scanIntervalMillis shouldBe 60000L
                val pollers = context.getBean(SuspendoPollers::class.java)
                pollers.schedulePoller.shouldNotBeNull()
                pollers.signalPoller.shouldNotBeNull()
                runBlocking { withTimeout(5.seconds) { resumed.await() } } shouldBe wait
            }
    }

    test("explicit SchedulePoller and SignalPoller beans override autoconfigured ones") {
        val journal = PollerCapableFakeJournal()
        val customSchedule = SchedulePoller(journal, scanInterval = Duration.ofHours(1), handlers = emptyMap())
        val customSignal = SignalPoller(journal, scanInterval = Duration.ofHours(1)) { }
        runner
            .withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("customSchedulePoller", SchedulePoller::class.java, Supplier { customSchedule })
            .withBean("customSignalPoller", SignalPoller::class.java, Supplier { customSignal })
            .run { context ->
                context.getBean(SuspendoPollers::class.java).schedulePoller shouldBe customSchedule
                context.getBean(SuspendoPollers::class.java).signalPoller shouldBe customSignal
            }
    }
})
