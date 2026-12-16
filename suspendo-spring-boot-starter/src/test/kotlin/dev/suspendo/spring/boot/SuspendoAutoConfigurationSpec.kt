package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.SchemaMismatchPolicy
import dev.suspendo.core.SchedulePoller
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.queueWorkflowId
import dev.suspendo.spring.SuspendoLifecycle
import dev.suspendo.spring.SuspendoPollers
import dev.suspendo.spring.SuspendoQueueSpecs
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
            context.getBean(SuspendoSettings::class.java).schemaMismatchPolicy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE
            context.getBean(SuspendoProperties::class.java).workers shouldBe 4
        }
    }

    test("properties override the defaults and reach the lifecycle") {
        runner
            .withBean("journal", Journal::class.java, journalSupplier)
            .withPropertyValues(
                "suspendo.workers=7",
                "suspendo.drain-timeout-millis=1500",
                "suspendo.schema-mismatch-policy=FAIL_FAST",
            )
            .run { context ->
                context.getBean(SuspendoProperties::class.java).workers shouldBe 7
                context.getBean(SuspendoSettings::class.java).workers shouldBe 7
                context.getBean(SuspendoSettings::class.java).drainTimeoutMillis shouldBe 1500L
                // relaxed binding: the enum name binds onto the settings the
                // host reads at its workflow call sites (D10 v2, issue #269)
                context.getBean(SuspendoProperties::class.java).schemaMismatchPolicy shouldBe SchemaMismatchPolicy.FAIL_FAST
                context.getBean(SuspendoSettings::class.java).schemaMismatchPolicy shouldBe SchemaMismatchPolicy.FAIL_FAST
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
                context.getBeanNamesForType(QueuePoller::class.java).isEmpty() shouldBe true
                val props = context.getBean(SuspendoProperties::class.java)
                props.queues.scanIntervalMillis shouldBe 200L
                props.queues.leaseDurationMillis shouldBe 30000L
            }
    }

    test("schedule, signal, and queue pollers autoconfigure from hook beans, bind properties, and dispatch work") {
        val wait = SignalWaitRecord(SignalWaitRef(WorkflowId("wf-1"), "ok"), "ok", null, SignalWaitStatus.WAITING)
        val boom = SignalWaitRecord(SignalWaitRef(WorkflowId("wf-boom"), "ok"), "ok", null, SignalWaitStatus.WAITING)
        val itemId = QueueItemId(1L)
        val queueItem = QueueItemRecord(
            itemId = itemId,
            queueName = "emails",
            deduplicationKey = null,
            workflowId = queueWorkflowId("emails", itemId),
            payload = "\"hello\"",
            status = QueueItemStatus.PENDING,
        )
        val journal = PollerCapableFakeJournal(initialWaits = listOf(boom, wait), initialQueueItems = listOf(queueItem))
        val resumed = CompletableDeferred<SignalWaitRecord>()
        val consumed = CompletableDeferred<String>()
        val capableSupplier: Supplier<Journal> = Supplier { journal }
        val handlersSupplier: Supplier<SuspendoScheduleHandlers> = Supplier { SuspendoScheduleHandlers(emptyMap()) }
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { w ->
                if (w.ref.workflowId.value == "wf-boom") error("boom")
                resumed.complete(w)
            }
        }
        val queuesSupplier: Supplier<SuspendoQueueSpecs> = Supplier {
            SuspendoQueueSpecs(
                listOf(QueueSpec<String>(name = "emails", maxConcurrency = 2) { payload -> consumed.complete(payload) }),
            )
        }
        runner
            .withBean("journal", Journal::class.java, capableSupplier)
            .withBean("scheduleHandlers", SuspendoScheduleHandlers::class.java, handlersSupplier)
            .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
            .withBean("queueSpecs", SuspendoQueueSpecs::class.java, queuesSupplier)
            .withPropertyValues(
                "suspendo.schedules.scan-interval-millis=60000",
                "suspendo.signals.scan-interval-millis=60000",
                "suspendo.queues.scan-interval-millis=50",
                "suspendo.queues.lease-duration-millis=15000",
            )
            .run { context ->
                val props = context.getBean(SuspendoProperties::class.java)
                props.schedules.scanIntervalMillis shouldBe 60000L
                props.signals.scanIntervalMillis shouldBe 60000L
                props.queues.scanIntervalMillis shouldBe 50L
                props.queues.leaseDurationMillis shouldBe 15000L
                val pollers = context.getBean(SuspendoPollers::class.java)
                pollers.schedulePoller.shouldNotBeNull()
                pollers.signalPoller.shouldNotBeNull()
                pollers.queuePoller.shouldNotBeNull()
                runBlocking { withTimeout(5.seconds) { resumed.await() } } shouldBe wait
                runBlocking { withTimeout(5.seconds) { consumed.await() } } shouldBe "hello"
            }
    }

    test("explicit SchedulePoller, SignalPoller, and QueuePoller beans override autoconfigured ones") {
        val journal = PollerCapableFakeJournal()
        val customSchedule = SchedulePoller(journal, scanInterval = Duration.ofHours(1), handlers = emptyMap())
        val customSignal = SignalPoller(journal, scanInterval = Duration.ofHours(1)) { }
        val customQueue = QueuePoller(journal, queues = emptyList(), scanInterval = Duration.ofHours(1))
        runner
            .withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("customSchedulePoller", SchedulePoller::class.java, Supplier { customSchedule })
            .withBean("customSignalPoller", SignalPoller::class.java, Supplier { customSignal })
            .withBean("customQueuePoller", QueuePoller::class.java, Supplier { customQueue })
            .run { context ->
                context.getBean(SuspendoPollers::class.java).schedulePoller shouldBe customSchedule
                context.getBean(SuspendoPollers::class.java).signalPoller shouldBe customSignal
                context.getBean(SuspendoPollers::class.java).queuePoller shouldBe customQueue
            }
    }
})
