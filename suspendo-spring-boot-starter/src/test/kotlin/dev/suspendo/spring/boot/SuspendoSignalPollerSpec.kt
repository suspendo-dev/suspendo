package dev.suspendo.spring.boot

import dev.suspendo.core.Journal
import dev.suspendo.core.SignalPoller
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.spring.SuspendoPollers
import dev.suspendo.spring.SuspendoSignalResumer
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.function.Supplier
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import org.springframework.boot.autoconfigure.AutoConfigurations
import org.springframework.boot.test.context.runner.ApplicationContextRunner

/**
 * The autoconfigured signal-poll resume lambda's failure semantics (issue #203),
 * the starter-owned wiring of the #174 poller contract:
 *
 * - a failed resumption is **logged** (`Suspendo signal resumption failed …`) and
 *   never aborts the scan — the wait queued after the failing one still delivers;
 * - a *cancelled* resumption propagates its [CancellationException] and ends the
 *   poller loop (cancellation always propagates — the loop never swallows it);
 * - a resumption still in flight **parks** the scan: waits are delivered strictly
 *   one at a time, never concurrently;
 * - a poller started on an already-cancelled scope ends as a *cancelled* job
 *   without ever scanning.
 *
 * The specs that start their own poller register an explicit empty
 * [SuspendoPollers] bean (the autoconfigured one is `@ConditionalOnMissingBean`),
 * so the lifecycle hosts nothing and the spec-owned loop is the journal's only
 * scan consumer — no race for the one-shot fake-journal scan. The hosted
 * (lifecycle) wiring itself is covered by `SuspendoAutoConfigurationSpec`'s
 * dispatch test and by the log test below.
 */
class SuspendoSignalPollerSpec : FunSpec({

    val runner = ApplicationContextRunner()
        .withConfiguration(AutoConfigurations.of(SuspendoAutoConfiguration::class.java))

    /** A WAITING signal wait record for `workflowId`, wait name fixed to "ok". */
    fun waitRecord(workflowId: String) =
        SignalWaitRecord(SignalWaitRef(WorkflowId(workflowId), "ok"), "ok", null, SignalWaitStatus.WAITING)

    test("a failed signal resumption is logged and the scan still delivers the next wait") {
        val boom = waitRecord("wf-boom")
        val ok = waitRecord("wf-ok")
        val journal = PollerCapableFakeJournal(initialWaits = listOf(boom, ok))
        val resumed = CompletableDeferred<SignalWaitRecord>()
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { w ->
                if (w.ref.workflowId.value == "wf-boom") error("boom")
                resumed.complete(w)
            }
        }
        // commons-logging has no SLF4J backend on this classpath and falls back
        // to JUL — capture the autoconfiguration's log records at the source
        val logger = java.util.logging.Logger.getLogger("dev.suspendo.spring.boot.SuspendoAutoConfiguration")
        val records = CopyOnWriteArrayList<java.util.logging.LogRecord>()
        val handler = object : java.util.logging.Handler() {
            override fun publish(record: java.util.logging.LogRecord) {
                records.add(record)
            }
            override fun flush() = Unit
            override fun close() = Unit
        }
        logger.addHandler(handler)
        try {
            runner
                .withBean("journal", Journal::class.java, Supplier { journal })
                .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
                .withPropertyValues("suspendo.signals.scan-interval-millis=60000")
                .run { context ->
                    // the wait queued after the failing one still delivers — the
                    // failed resumption never aborted the hosted scan
                    runBlocking { withTimeout(5.seconds) { resumed.await() } } shouldBe ok
                    // and the failure itself reached the log, with its cause
                    records.any {
                        it.level == java.util.logging.Level.SEVERE &&
                            it.message.startsWith("Suspendo signal resumption failed") &&
                            it.thrown?.message == "boom"
                    } shouldBe true
                }
        } finally {
            logger.removeHandler(handler)
        }
    }

    test("a cancelled signal resumption propagates and stops the poller loop") {
        val stop = waitRecord("wf-a-stop")
        val later = waitRecord("wf-z-later")
        val journal = PollerCapableFakeJournal(initialWaits = listOf(stop, later))
        val laterResumed = CompletableDeferred<SignalWaitRecord>()
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { w ->
                if (w.ref.workflowId.value == "wf-a-stop") throw CancellationException("cancelled resumption")
                laterResumed.complete(w)
            }
        }
        runner
            .withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
            .withBean("suspendoPollers", SuspendoPollers::class.java, Supplier { SuspendoPollers() })
            .run { context ->
                val poller = context.getBean(SignalPoller::class.java)
                val scope = CoroutineScope(SupervisorJob())
                val job = poller.start(scope)
                try {
                    // cancellation always propagates: the cancelled resumption ends
                    // the loop as a cancelled job
                    runBlocking { withTimeout(5.seconds) { while (!job.isCompleted) delay(10) } }
                    job.isCancelled shouldBe true
                    // and the wait queued behind it was never delivered
                    laterResumed.isCompleted shouldBe false
                } finally {
                    scope.cancel()
                }
            }
    }

    test("a resumption still in flight parks the scan — the next wait is not delivered concurrently") {
        val hold = waitRecord("wf-hold")
        val next = waitRecord("wf-next")
        val journal = PollerCapableFakeJournal(initialWaits = listOf(hold, next))
        val holdLatch = CompletableDeferred<Unit>() // never completed — parks the scan
        val nextResumed = CompletableDeferred<SignalWaitRecord>()
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { w ->
                if (w.ref.workflowId.value == "wf-hold") holdLatch.await()
                else nextResumed.complete(w)
            }
        }
        runner
            .withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
            .withBean("suspendoPollers", SuspendoPollers::class.java, Supplier { SuspendoPollers() })
            .run { context ->
                val poller = context.getBean(SignalPoller::class.java)
                val scope = CoroutineScope(SupervisorJob())
                val job = poller.start(scope)
                try {
                    // the parked resumption holds the whole scan: the second wait
                    // cannot deliver while the first is still in flight — waiting
                    // for it must time out (structurally impossible, not slow)
                    shouldThrow<TimeoutCancellationException> {
                        runBlocking { withTimeout(500.milliseconds) { nextResumed.await() } }
                    }
                } finally {
                    job.cancel()
                    scope.cancel()
                }
            }
    }

    test("a poller started on a cancelled scope ends cancelled without scanning") {
        val wait = waitRecord("wf-cold")
        val journal = PollerCapableFakeJournal(initialWaits = listOf(wait))
        val resumed = CompletableDeferred<SignalWaitRecord>()
        val resumerSupplier: Supplier<SuspendoSignalResumer> = Supplier {
            SuspendoSignalResumer { resumed.complete(it) }
        }
        runner
            .withBean("journal", Journal::class.java, Supplier { journal })
            .withBean("signalResumer", SuspendoSignalResumer::class.java, resumerSupplier)
            .withBean("suspendoPollers", SuspendoPollers::class.java, Supplier { SuspendoPollers() })
            .run { context ->
                val poller = context.getBean(SignalPoller::class.java)
                val scope = CoroutineScope(SupervisorJob())
                scope.cancel() // cancelled BEFORE start — the loop must inherit it
                val job = poller.start(scope)
                runBlocking { withTimeout(5.seconds) { while (!job.isCompleted) delay(10) } }
                // the cancellation propagated into the job state, not a normal end
                job.isCancelled shouldBe true
                // and no scan ran against the dead scope
                resumed.isCompleted shouldBe false
            }
    }
})
