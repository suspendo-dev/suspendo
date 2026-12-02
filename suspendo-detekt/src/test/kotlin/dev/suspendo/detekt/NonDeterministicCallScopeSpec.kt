package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.test.lint
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain

/**
 * Negative cases and scoping boundaries for [NonDeterministicCallInWorkflow]:
 * calls inside `step { }`, calls outside any workflow, non-matching names like
 * `workflowContext`, durable Suspendo APIs, conflicting imports, and nested
 * lambdas / step arguments.
 */
class NonDeterministicCallScopeSpec : FunSpec({

    fun lint(code: String) = NonDeterministicCallInWorkflow().lint(code)

    test("allows all non-deterministic calls when wrapped inside step { } including named and nested lambdas") {
        val code = """
            import java.io.File
            import java.io.FileInputStream
            import java.net.Socket
            import java.net.URL
            import java.net.http.HttpClient
            import java.nio.file.Files
            import java.nio.file.Path
            import java.time.Clock
            import java.time.Instant
            import java.time.LocalDate
            import java.time.LocalDateTime
            import java.util.Date
            import java.util.UUID
            import kotlin.random.Random
            import kotlinx.coroutines.delay

            suspend fun run(client: HttpClient, req: Any, handler: Any) {
                Suspendo.workflow(id, journal) {
                    step("all-inside-step") {
                        System.currentTimeMillis()
                        System.nanoTime()
                        Instant.now()
                        LocalDateTime.now()
                        LocalDate.now()
                        Clock.systemUTC()
                        Date()
                        Random.nextInt()
                        UUID.randomUUID()
                        delay(100)
                        File("a.txt").readText()
                        Files.readString(Path.of("a.txt"))
                        FileInputStream("a.txt")
                        Socket("example.com", 80)
                        URL("https://example.com").openStream()
                        client.send(req, handler)
                        listOf(1, 2).forEach { Random.nextDouble() }
                        "ok"
                    }
                    step(name = "named-block", block = {
                        Instant.now().toString()
                    })
                    step("labeled") label@{
                        UUID.randomUUID().toString()
                    }
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("ignores calls outside workflow and inside non-matching names like workflowContext") {
        val code = """
            import java.io.File
            import java.net.Socket
            import java.time.Instant
            import java.util.Date
            import java.util.UUID
            import kotlin.random.Random
            import kotlinx.coroutines.delay

            suspend fun outsideWorkflow() {
                System.currentTimeMillis()
                Instant.now()
                Date()
                Random.nextInt()
                UUID.randomUUID()
                delay(100)
                File("a.txt").readText()
                Socket("example.com", 80)

                workflowContext {
                    System.currentTimeMillis()
                    Instant.now()
                    UUID.randomUUID()
                    delay(50)
                }

                myWorkflow {
                    Random.nextDouble()
                }

                // Arguments evaluated before entering the workflow body are outside the workflow lambda
                Suspendo.workflow(WorkflowId(UUID.randomUUID().toString()), journal) {
                    step("ok") { "done" }
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("allows durable Suspendo APIs, deterministic calls, and handle construction before step") {
        val code = """
            import com.example.CustomMailer
            import java.io.File
            import java.net.URL
            import java.nio.file.Path
            import java.time.Clock
            import java.time.Duration
            import java.time.Instant
            import java.time.ZoneOffset
            import java.util.Date
            import java.util.UUID
            import kotlin.random.Random

            suspend fun run(mailer: CustomMailer, fixed: Instant, bytes: ByteArray) {
                Suspendo.workflow(id, journal) {
                    val now = clock.now()
                    delayUntil("wait", Duration.ofHours(1))
                    val fixedClock = Clock.fixed(fixed, ZoneOffset.UTC)
                    val parsed = UUID.fromString("00000000-0000-0000-0000-000000000000")
                    val deterministic = UUID.nameUUIDFromBytes(bytes)
                    val seeded = Random(42)
                    val n = seeded.nextInt()
                    val epoch = Date(0L)
                    val file = File("config.yml")
                    val path = Path.of("config.yml")
                    val url = URL("https://example.com")
                    mailer.send("user@example.com", "hi")
                    val body = step("io") {
                        file.readText() + path.toString() + url.openStream().toString()
                    }
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("respects conflicting custom imports and avoids false positives on receiver-qualified delay") {
        val code = """
            import com.example.Date
            import com.example.Instant
            import com.example.Random
            import com.example.delay

            suspend fun run(svc: Any) {
                Suspendo.workflow(id, journal) {
                    Instant.now()
                    Date()
                    Random.nextInt()
                    delay(100)
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()

        val receiverDelay = """
            suspend fun run(svc: MyService) {
                Suspendo.workflow(id, journal) {
                    svc.delay(100)
                }
            }
        """.trimIndent()

        lint(receiverDelay).shouldBeEmpty()
    }

    test("flags non-deterministic calls in named workflow block, nested lambdas, step arguments, and post-step lines") {
        val code = """
            import java.time.Instant
            import java.util.UUID

            suspend fun run(items: List<String>) {
                Suspendo.workflow(workflowId = id, journal = journal, block = {
                    items.forEach { _ ->
                        Instant.now()
                    }
                    step("item-${'$'}{UUID.randomUUID()}") {
                        Instant.now().toString()
                    }
                    // After step exits, workflow scope is active again
                    System.currentTimeMillis()
                })
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(3)
        findings[0].message.shouldContain("java.time.Instant.now")
        findings[1].message.shouldContain("java.util.UUID.randomUUID")
        findings[2].message.shouldContain("java.lang.System.currentTimeMillis")
    }

    test("handles star imports, kotlin.random extension imports, and nested workflow inside step") {
        val code = """
            import java.io.*
            import java.net.http.*
            import java.time.*
            import kotlin.random.nextInt
            import kotlinx.coroutines.*

            suspend fun run(file: File, client: HttpClient, req: Any, handler: Any) {
                Suspendo.workflow(id, journal) {
                    file.readText()
                    client.send(req, handler)
                    LocalDate.now()
                    nextInt(1..10)
                    delay(50)
                    step("spawn") {
                        Suspendo.workflow(childId, journal) {
                            Instant.now()
                        }
                    }
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(6)
        findings[0].message.shouldContain("java.io.File.readText")
        findings[1].message.shouldContain("java.net.http.HttpClient.send")
        findings[2].message.shouldContain("java.time.LocalDate.now")
        findings[3].message.shouldContain("kotlin.random.Random.nextInt")
        findings[4].message.shouldContain("kotlinx.coroutines.delay")
        findings[5].message.shouldContain("java.time.Instant.now")
    }
})
