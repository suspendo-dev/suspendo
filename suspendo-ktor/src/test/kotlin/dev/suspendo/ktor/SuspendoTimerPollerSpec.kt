package dev.suspendo.ktor

import io.kotest.matchers.types.shouldBeInstanceOf
import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Plugin-owned timer poller wiring ([Suspendo] `timers { ... }` block, design
 * notes D4): the poller is opt-in, fails fast on a timer-incapable journal,
 * starts/stops with the application, is cancelled before the workers drain,
 * resumes due runs, and isolates a failing resumption from the loop. All
 * waiting in these tests is bounded `await` on a deferred — no real sleeps.
 */
class SuspendoTimerPollerSpec : FunSpec({

    test("configuration defaults: timers block absent") {
        val config = SuspendoConfig()

        config.timers shouldBe null
    }

    test("no poller without the timers block — backwards compatible") {
        val app = TestApplication {
            application { install(Suspendo) { journal = NoOpJournal } }
        }
        try {
            runBlocking { app.start() }

            app.application.attributes.getOrNull(SuspendoTimerPollerJobKey) shouldBe null
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("timers block with a journal that does not implement timers fails fast at startup") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = NoOpJournal
                    timers {
                        scanInterval = 1.seconds
                        resume = { }
                    }
                }
            }
        }
        try {
            shouldThrow<IllegalStateException> { runBlocking { app.start() } }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the poller starts with the application and is cancelled by shutdown") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = InMemoryJournal()
                    timers {
                        scanInterval = 1.hours
                        resume = { }
                    }
                }
            }
        }
        try {
            app.application.attributes.getOrNull(SuspendoTimerPollerJobKey) shouldBe null
            runBlocking { app.start() }
            val application = app.application // keep the reference: stop() unloads the instance
            val job = application.attributes[SuspendoTimerPollerJobKey]
            job.isActive shouldBe true

            runBlocking { app.stop() }

            job.isCancelled shouldBe true
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a due timer resumes a run through the plugin-owned poller") {
        val timerJournal = InMemoryJournal()
        val ref = TimerRef(WorkflowId("wf-timer"), "remind")
        timerJournal.scheduleTimer(TimerRecord(ref, Instant.now().minusSeconds(60), TimerStatus.SCHEDULED))
        val resumed = CompletableDeferred<TimerRecord>()
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = timerJournal
                    timers {
                        resume = { timer ->
                            // complete only after the resumed run journaled its step,
                            // so the awaiting test observes the full resumption
                            // the plugin val `Suspendo` shadows the engine object here — qualify
                            dev.suspendo.core.Suspendo.workflow(timer.ref.workflowId, timerJournal) {
                                step("post-sleep") { "done" }
                            }
                            resumed.complete(timer)
                        }
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }

            val delivered = runBlocking { withTimeout(10.seconds) { resumed.await() } }

            delivered.ref shouldBe ref
            timerJournal
                .lookup(StepRef(WorkflowId("wf-timer"), "post-sleep"))
                .shouldBeInstanceOf<StepOutcome.Completed>()
                .payload shouldBe "done"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a failing resumption does not kill the loop — errors are isolated per run") {
        val timerJournal = InMemoryJournal()
        timerJournal.scheduleTimer(
            TimerRecord(TimerRef(WorkflowId("wf-boom"), "remind"), Instant.now(), TimerStatus.SCHEDULED),
        )
        timerJournal.scheduleTimer(
            TimerRecord(TimerRef(WorkflowId("wf-ok"), "remind"), Instant.now(), TimerStatus.SCHEDULED),
        )
        val resumed = CompletableDeferred<TimerRecord>()
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = timerJournal
                    timers {
                        resume = { timer ->
                            if (timer.ref.workflowId.value == "wf-boom") error("boom")
                            resumed.complete(timer)
                        }
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }

            // The scan delivers both timers; the first resumption fails its own
            // coroutine, the second completes — the loop survived both.
            runBlocking { withTimeout(10.seconds) { resumed.await() } }
            val job = app.application.attributes[SuspendoTimerPollerJobKey]
            job.isActive shouldBe true
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("one failed scan does not stop later timer wake-ups") {
        val inner = InMemoryJournal()
        val scans = AtomicInteger()
        val timerJournal = object : Journal by inner {
            override suspend fun pollDueTimers(now: Instant): List<TimerRecord> {
                if (scans.incrementAndGet() == 1) error("scan blip")
                return inner.pollDueTimers(now)
            }
        }
        timerJournal.scheduleTimer(
            TimerRecord(TimerRef(WorkflowId("wf-after-blip"), "remind"), Instant.now(), TimerStatus.SCHEDULED),
        )
        val resumed = CompletableDeferred<TimerRecord>()
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = timerJournal
                    timers {
                        scanInterval = 50.milliseconds
                        resume = { timer -> resumed.complete(timer) }
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }

            // scan 1 failed (the blip); a later scan still delivers the due timer
            runBlocking { withTimeout(10.seconds) { resumed.await() } }
            val job = app.application.attributes[SuspendoTimerPollerJobKey]
            job.isActive shouldBe true
            scans.get() shouldBeGreaterThan 1
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the poller is cancelled before the workers drain — documented shutdown order") {
        var pollerActiveWhenStoppingBegan: Boolean? = null
        var pollerActiveAfterPluginHandlers: Boolean? = null
        val app = TestApplication {
            application {
                // Subscribed BEFORE the plugin: runs before both of the plugin's
                // ApplicationStopping handlers, so the poller is provably still
                // running when stopping begins.
                monitor.subscribe(ApplicationStopping) {
                    pollerActiveWhenStoppingBegan = attributes.getOrNull(SuspendoTimerPollerJobKey)?.isActive
                }
                install(Suspendo) {
                    journal = InMemoryJournal()
                    timers {
                        scanInterval = 1.hours
                        resume = { }
                    }
                }
                // Subscribed AFTER the plugin: Ktor runs ApplicationStopping handlers
                // sequentially in subscription order, so by the time this runs, both
                // plugin handlers have completed. Observing the already-cancelled
                // poller job together with the drain result the second plugin handler
                // recorded proves the cancel handler ran before the drain handler.
                monitor.subscribe(ApplicationStopping) {
                    pollerActiveAfterPluginHandlers = attributes.getOrNull(SuspendoTimerPollerJobKey)?.isActive
                }
            }
        }
        try {
            runBlocking { app.start() }
            val application = app.application // keep the reference: stop() unloads the instance

            runBlocking { app.stop() }

            pollerActiveWhenStoppingBegan shouldBe true
            pollerActiveAfterPluginHandlers shouldBe false
            application.attributes[SuspendoDrainResultKey] shouldBe DrainResult.Drained
        } finally {
            runBlocking { app.stop() }
        }
    }
})
