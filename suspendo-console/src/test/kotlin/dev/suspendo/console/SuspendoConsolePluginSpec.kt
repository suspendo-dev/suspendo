package dev.suspendo.console

import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.runBlocking
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The `SuspendoConsole` plugin (issue #297, design notes D25 slice 1):
 * configuration defaults and overrides, the install fail-fasts (mirroring the
 * admin { } block), and the mount at [ConsoleConfig.basePath].
 */
class SuspendoConsolePluginSpec : FunSpec({

    test("configuration defaults: /console basePath, page size 50, no journal, no maxKeyAge guardrail") {
        val config = ConsoleConfig()
        config.basePath shouldBe "/console"
        config.pageSize shouldBe 50
        config.journal shouldBe null
        config.sideEffectMaxKeyAge shouldBe null
    }

    test("config overrides: basePath and pageSize rebind") {
        val config = ConsoleConfig()
        config.basePath = "/ops"
        config.pageSize = 10
        config.basePath shouldBe "/ops"
        config.pageSize shouldBe 10
    }

    test("installing without a journal fails fast at startup") {
        val app = TestApplication {
            application { install(SuspendoConsole) { } }
        }
        try {
            shouldThrow<IllegalStateException> { runBlocking { app.start() } }
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("installing with a journal lacking RunListing fails fast at startup") {
        val app = TestApplication {
            application { install(SuspendoConsole) { journal = NoOpJournal } }
        }
        try {
            val thrown = shouldThrow<IllegalStateException> { runBlocking { app.start() } }
            thrown.message shouldContain "RunListing"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a non-positive page size, a blank basePath, or a bad maxKeyAge guardrail fails fast at startup") {
        for (invalid in listOf<ConsoleConfig.() -> Unit>(
            { pageSize = 0 },
            { pageSize = -1 },
            { basePath = " " },
            { sideEffectMaxKeyAge = 0.seconds },
            { sideEffectMaxKeyAge = (-1).seconds },
            { sideEffectMaxKeyAge = Duration.INFINITE },
        )) {
            val app = TestApplication {
                application {
                    install(SuspendoConsole) {
                        journal = InMemoryJournal()
                        this@install.invalid()
                    }
                }
            }
            try {
                shouldThrow<IllegalArgumentException> { runBlocking { app.start() } }
            } finally {
                runBlocking { app.stop() }
            }
        }
    }

    test("serves the layout shell at the default basePath") {
        val app = TestApplication {
            application { install(SuspendoConsole) { journal = InMemoryJournal() } }
        }
        try {
            runBlocking { app.start() }
            val response = app.client.get("/console")
            response.status.value shouldBe 200
            val html = response.bodyAsText()
            html shouldContain "<nav"
            html shouldContain "Suspendo console"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a custom basePath mounts the console elsewhere") {
        val app = TestApplication {
            application {
                install(SuspendoConsole) {
                    journal = InMemoryJournal()
                    basePath = "/ops"
                }
            }
        }
        try {
            runBlocking { app.start() }
            app.client.get("/ops").status.value shouldBe 200
            app.client.get("/console").status.value shouldBe 404
        } finally {
            runBlocking { app.stop() }
        }
    }
})
