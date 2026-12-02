package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.test.lint
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain

/**
 * Positive detection coverage for [NonDeterministicCallInWorkflow] across every
 * D14 Tier-1 category: system clock, `java.time`, `java.util.Date`, random
 * generators, `UUID.randomUUID`, `kotlinx.coroutines.delay`, file I/O, and
 * network I/O.
 */
class NonDeterministicCallInWorkflowSpec : FunSpec({

    fun lint(code: String) = NonDeterministicCallInWorkflow().lint(code)

    test("flags System.currentTimeMillis and System.nanoTime outside step, including FQN and static imports") {
        val code = """
            import java.lang.System.nanoTime

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    val a = System.currentTimeMillis()
                    val b = java.lang.System.currentTimeMillis()
                    val c = System.nanoTime()
                    val d = nanoTime()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(4)
        findings[0].message.shouldContain("java.lang.System.currentTimeMillis")
        findings[0].message.shouldContain("D14")
        findings[0].message.shouldContain("Move inside step { } or use the durable APIs")
        findings[2].message.shouldContain("java.lang.System.nanoTime")
        findings[3].message.shouldContain("java.lang.System.nanoTime")
    }

    test("flags java.time now() and Clock.system* calls plus Clock.System.now()") {
        val code = """
            import java.time.Clock
            import java.time.Instant
            import java.time.LocalDate
            import java.time.LocalDateTime
            import java.time.ZonedDateTime
            import java.time.ZoneOffset

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    Instant.now()
                    LocalDateTime.now()
                    LocalDate.now()
                    ZonedDateTime.now()
                    Clock.systemUTC()
                    Clock.systemDefaultZone()
                    Clock.system(ZoneOffset.UTC)
                    Clock.System.now()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(8)
        findings[0].message.shouldContain("java.time.Instant.now")
        findings[1].message.shouldContain("java.time.LocalDateTime.now")
        findings[2].message.shouldContain("java.time.LocalDate.now")
        findings[3].message.shouldContain("java.time.ZonedDateTime.now")
        findings[4].message.shouldContain("java.time.Clock.systemUTC")
        findings[5].message.shouldContain("java.time.Clock.systemDefaultZone")
        findings[6].message.shouldContain("java.time.Clock.system")
        findings[7].message.shouldContain("Clock.System.now")
        findings.forEach { finding ->
            finding.message.shouldContain("WorkflowContext.clock")
            finding.message.shouldContain("D14")
        }
    }

    test("flags java.util.Date zero-arg constructor") {
        val code = """
            import java.util.Date

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    val a = Date()
                    val b = java.util.Date()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(2)
        findings.forEach {
            it.message.shouldContain("java.util.Date")
            it.message.shouldContain("D14")
        }
    }

    test("flags kotlin.random.Random, kotlin.random.next*, and JVM random sources") {
        val code = """
            import java.security.SecureRandom
            import java.util.concurrent.ThreadLocalRandom
            import kotlin.random.Random
            import kotlin.random.Random.Default.nextDouble

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    val a = Random.nextInt()
                    val b = Random.Default.nextLong()
                    val c = kotlin.random.Random.nextBoolean()
                    val d = nextDouble()
                    val e = java.util.Random()
                    val f = SecureRandom()
                    val g = ThreadLocalRandom.current()
                    val h = Math.random()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(8)
        findings[0].message.shouldContain("kotlin.random.Random.nextInt")
        findings[1].message.shouldContain("kotlin.random.Random.nextLong")
        findings[2].message.shouldContain("kotlin.random.Random.nextBoolean")
        findings[3].message.shouldContain("kotlin.random.Random.nextDouble")
        findings[4].message.shouldContain("java.util.Random")
        findings[5].message.shouldContain("java.security.SecureRandom")
        findings[6].message.shouldContain("java.util.concurrent.ThreadLocalRandom.current")
        findings[7].message.shouldContain("java.lang.Math.random")
    }

    test("flags java.util.UUID.randomUUID qualified, FQN, and statically imported") {
        val code = """
            import java.util.UUID
            import java.util.UUID.randomUUID as newId

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    val a = UUID.randomUUID()
                    val b = java.util.UUID.randomUUID()
                    val c = newId()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(3)
        findings.forEach {
            it.message.shouldContain("java.util.UUID.randomUUID")
            it.message.shouldContain("D14")
            it.message.shouldContain("Move inside step { } or use the durable APIs")
        }
    }

    test("flags kotlinx.coroutines.delay and points callers to durable delayUntil") {
        val code = """
            import kotlinx.coroutines.delay
            import kotlinx.coroutines.delay as coroutineSleep

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    delay(1000)
                    kotlinx.coroutines.delay(500)
                    coroutineSleep(250)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(3)
        findings.forEach {
            it.message.shouldContain("kotlinx.coroutines.delay")
            it.message.shouldContain("delayUntil")
            it.message.shouldContain("D14")
            it.message.shouldContain("Move inside step { } or use the durable APIs")
        }
    }

    test("flags java.io and java.nio file reads and streams") {
        val code = """
            import java.io.File
            import java.io.FileInputStream
            import java.io.FileReader
            import java.nio.channels.FileChannel
            import java.nio.file.Files
            import java.nio.file.Path
            import kotlin.io.path.readLines

            suspend fun run(existingFile: File, existingPath: Path) {
                Suspendo.workflow(id, journal) {
                    File("a.txt").readText()
                    existingFile.readBytes()
                    Files.readString(existingPath)
                    Files.readAllBytes(existingPath)
                    Path.of("b.txt").readText()
                    existingPath.readLines()
                    FileInputStream("c.txt")
                    FileReader("d.txt")
                    FileChannel.open(existingPath)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(9)
        findings[0].message.shouldContain("java.io.File.readText")
        findings[1].message.shouldContain("java.io.File.readBytes")
        findings[2].message.shouldContain("java.nio.file.Files.readString")
        findings[3].message.shouldContain("java.nio.file.Files.readAllBytes")
        findings[4].message.shouldContain("java.nio.file.Path.readText")
        findings[5].message.shouldContain("kotlin.io.path.readLines")
        findings[6].message.shouldContain("java.io.FileInputStream")
        findings[7].message.shouldContain("java.io.FileReader")
        findings[8].message.shouldContain("java.nio.channels.FileChannel.open")
    }

    test("flags java.net Socket, URL openStream/openConnection, and HttpClient send") {
        val code = """
            import java.net.InetAddress
            import java.net.ServerSocket
            import java.net.Socket
            import java.net.URL
            import java.net.http.HttpClient
            import java.nio.channels.SocketChannel

            suspend fun run(url: URL, client: HttpClient, req: Any, handler: Any) {
                Suspendo.workflow(id, journal) {
                    Socket("example.com", 80)
                    ServerSocket(8080)
                    SocketChannel.open()
                    InetAddress.getByName("example.com")
                    URL("https://example.com").openStream()
                    url.openConnection()
                    URL("https://example.com").readText()
                    HttpClient.newHttpClient().send(req, handler)
                    client.send(req, handler)
                    client.sendAsync(req, handler)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(10)
        findings[0].message.shouldContain("java.net.Socket")
        findings[1].message.shouldContain("java.net.ServerSocket")
        findings[2].message.shouldContain("java.nio.channels.SocketChannel.open")
        findings[3].message.shouldContain("java.net.InetAddress.getByName")
        findings[4].message.shouldContain("java.net.URL.openStream")
        findings[5].message.shouldContain("java.net.URL.openConnection")
        findings[6].message.shouldContain("java.net.URL.readText")
        findings[7].message.shouldContain("java.net.http.HttpClient.send")
        findings[8].message.shouldContain("java.net.http.HttpClient.send")
        findings[9].message.shouldContain("java.net.http.HttpClient.sendAsync")
    }
})
