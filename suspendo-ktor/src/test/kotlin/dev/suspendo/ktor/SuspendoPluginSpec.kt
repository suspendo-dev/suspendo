package dev.suspendo.ktor

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration.Companion.seconds

class SuspendoPluginSpec : FunSpec({

    test("configuration defaults: CPU-count workers, 30s drain, no journal") {
        val config = SuspendoConfig()

        config.workers shouldBe Runtime.getRuntime().availableProcessors()
        config.drainTimeout shouldBe 30.seconds
        config.journal shouldBe null
    }

    test("installing without a journal fails fast at startup") {
        val app = TestApplication {
            application { install(Suspendo) { workers = 1 } }
        }
        try {
            shouldThrow<IllegalStateException> { runBlocking { app.start() } }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("non-positive worker count is rejected at startup") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = NoOpJournal
                    workers = 0
                }
            }
        }
        try {
            shouldThrow<IllegalArgumentException> { runBlocking { app.start() } }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("workers start with the application and are active") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = NoOpJournal
                    workers = 2
                }
            }
        }
        try {
            app.application.attributes.getOrNull(SuspendoWorkerHostKey) shouldBe null
            runBlocking { app.start() }

            val host = app.application.attributes[SuspendoWorkerHostKey] as PollingWorkerHost
            val jobs = host.workerJobs()
            jobs.size shouldBe 2
            jobs.all { it.isActive } shouldBe true
            host.isDraining() shouldBe false
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("worker count defaults to the CPU count") {
        val app = TestApplication {
            application { install(Suspendo) { journal = NoOpJournal } }
        }
        try {
            runBlocking { app.start() }

            val host = app.application.attributes[SuspendoWorkerHostKey] as PollingWorkerHost
            host.workerJobs().size shouldBe Runtime.getRuntime().availableProcessors()
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("shutdown drains and releases every worker — no dangling coroutines") {
        var drainingAtStop: Boolean? = null
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = NoOpJournal
                    workers = 2
                }
                // subscribed after the plugin, so the plugin's handler (drain + close) runs first
                monitor.subscribe(ApplicationStopping) {
                    val host = attributes[SuspendoWorkerHostKey] as PollingWorkerHost
                    drainingAtStop = host.isDraining()
                }
            }
        }
        try {
            runBlocking { app.start() }
            val application = app.application // keep the reference: stop() unloads the instance
            val host = application.attributes[SuspendoWorkerHostKey] as PollingWorkerHost

            runBlocking { app.stop() }

            drainingAtStop shouldBe true
            application.attributes[SuspendoDrainResultKey] shouldBe DrainResult.Drained
            val jobs = host.workerJobs()
            jobs.isNotEmpty() shouldBe true
            jobs.all { it.isCompleted } shouldBe true
            jobs.none { it.isActive } shouldBe true
        } finally {
            runBlocking { app.stop() }
        }
    }
})
