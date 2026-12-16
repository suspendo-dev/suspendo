package dev.suspendo.ktor

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import dev.suspendo.core.Suspendo as CoreSuspendo

class SuspendoQueuesSpec : FunSpec({

    test("queues block defaults to absent, matches engine defaults, and leaves no poller job") {
        SuspendoConfig().queues shouldBe null
        QueuesConfig().scanInterval shouldBe 200.milliseconds
        QueuesConfig().leaseDuration shouldBe 30.seconds

        val app = TestApplication { application { install(Suspendo) { journal = NoOpJournal } } }
        try {
            runBlocking { app.start() }
            app.application.attributes.getOrNull(SuspendoQueuePollerJobKey) shouldBe null
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("queues block fails fast on incapable journal, non-positive durations, or duplicate names") {
        fun startWith(configure: SuspendoConfig.() -> Unit) {
            val app = TestApplication { application { install(Suspendo) { configure() } } }
            try {
                runBlocking { app.start() }
            } finally {
                runBlocking { app.stop() }
            }
        }
        val spec = QueueSpec<String>(name = "emails", maxConcurrency = 2) { }
        shouldThrow<IllegalStateException> {
            startWith { journal = NoOpJournal; queues { specs += spec } }
        }
        shouldThrow<IllegalArgumentException> {
            startWith { journal = InMemoryJournal(); queues { scanInterval = Duration.ZERO; specs += spec } }
        }
        shouldThrow<IllegalArgumentException> {
            startWith { journal = InMemoryJournal(); queues { leaseDuration = Duration.ZERO; specs += spec } }
        }
        shouldThrow<IllegalArgumentException> {
            startWith { journal = InMemoryJournal(); queues { specs += spec; specs += spec } }
        }
    }

    test("queues block consumes enqueued items, isolates failures, and cancels poller before drain") {
        val journal = InMemoryJournal()
        val okEnqueued = runBlocking {
            CoreSuspendo.enqueue(journal, "emails", "boom")
            CoreSuspendo.enqueue(journal, "emails", "welcome").shouldBeInstanceOf<EnqueueResult.Accepted>()
        }
        val done = CompletableDeferred<String>()
        var activeBeforeStop: Boolean? = null
        var activeAfterPlugin: Boolean? = null

        val app = TestApplication {
            application {
                monitor.subscribe(ApplicationStopping) {
                    activeBeforeStop = attributes.getOrNull(SuspendoQueuePollerJobKey)?.isActive
                }
                install(Suspendo) {
                    this.journal = journal
                    queues {
                        scanInterval = 20.milliseconds
                        leaseDuration = 5.seconds
                        specs += QueueSpec<String>(name = "emails", maxConcurrency = 2) { payload ->
                            if (payload == "boom") error("delivery failed")
                            val sent = step("send") { "sent:$payload" }
                            done.complete(requireNotNull(sent))
                        }
                    }
                }
                monitor.subscribe(ApplicationStopping) {
                    activeAfterPlugin = attributes.getOrNull(SuspendoQueuePollerJobKey)?.isActive
                }
            }
        }
        try {
            runBlocking { app.start() }
            val application = app.application
            runBlocking { withTimeout(10.seconds) { done.await() } } shouldBe "sent:welcome"
            runBlocking {
                journal
                    .lookup(StepRef(okEnqueued.workflowId, "send"))
                    .shouldBeInstanceOf<StepOutcome.Completed>()
                    .payload shouldBe "sent:welcome"
                // QueuePoller.executeClaimed journals the item outcome only after the
                // handler returns, and `done` fires inside the handler — wait (bounded)
                // for both items to reach a terminal state before asserting them
                // exactly (issue #185).
                withTimeout(10.seconds) {
                    val terminal = setOf(QueueItemStatus.COMPLETED, QueueItemStatus.FAILED, QueueItemStatus.DEAD)
                    while (!journal.listQueueItems("emails").all { it.status in terminal }) delay(10)
                }
                journal.listQueueItems("emails").map { it.status } shouldBe listOf(
                    QueueItemStatus.FAILED,
                    QueueItemStatus.COMPLETED,
                )
            }
            application.attributes[SuspendoQueuePollerJobKey].isActive shouldBe true

            runBlocking { app.stop() }
            activeBeforeStop shouldBe true
            activeAfterPlugin shouldBe false
            application.attributes[SuspendoDrainResultKey] shouldBe DrainResult.Drained
        } finally {
            runBlocking { app.stop() }
        }
    }
})
