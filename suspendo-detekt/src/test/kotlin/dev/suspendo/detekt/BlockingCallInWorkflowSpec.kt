package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.lint
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.string.shouldContain

/**
 * Detection coverage for [BlockingCallInWorkflow]: `kotlinx.coroutines.runBlocking`,
 * `Thread.sleep`, `TimeUnit.*.sleep`, `Thread.join`, and `wait` inside a
 * workflow body outside `step { }`, across qualified, FQN, static-import, and
 * alias shapes; scope and suppression negatives; `active`/`ignoredCalls` knobs.
 */
class BlockingCallInWorkflowSpec : FunSpec({

    fun lint(code: String) = BlockingCallInWorkflow().lint(code)

    test("flags kotlinx.coroutines.runBlocking unqualified, FQN-qualified, and aliased") {
        val code = """
            import kotlinx.coroutines.runBlocking as blockUntil

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    runBlocking { step("a") { } }
                    kotlinx.coroutines.runBlocking { step("b") { } }
                    blockUntil { step("c") { } }
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(3)
        findings.forEach {
            it.message.shouldContain("kotlinx.coroutines.runBlocking")
            it.message.shouldContain("deadlock")
            it.message.shouldContain("launch/async")
        }
    }

    test("flags Thread.sleep, Thread.currentThread().sleep, FQN, and aliased static imports") {
        val code = """
            import java.lang.Thread.sleep as pause

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    Thread.sleep(100)
                    java.lang.Thread.sleep(200)
                    Thread.currentThread().sleep(300)
                    pause(400)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(4)
        findings.forEach {
            it.message.shouldContain("java.lang.Thread.sleep")
            it.message.shouldContain("blocks a workflow worker thread")
        }
    }

    test("flags TimeUnit.*.sleep shapes including alias imports") {
        val code = """
            import java.util.concurrent.TimeUnit
            import java.util.concurrent.TimeUnit as TU

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    TimeUnit.SECONDS.sleep(1)
                    TimeUnit.MILLISECONDS.sleep(2)
                    java.util.concurrent.TimeUnit.HOURS.sleep(3)
                    TU.MINUTES.sleep(4)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(4)
        findings.forEach { it.message.shouldContain("java.util.concurrent.TimeUnit.sleep") }
    }

    test("flags join on Thread receivers and thread-named variables") {
        val code = """
            suspend fun run(thread: Thread, workerThread: Thread) {
                Suspendo.workflow(id, journal) {
                    thread.join()
                    workerThread.join(1_000)
                    threadObj.join(1_000, 0)
                    Thread.currentThread().join()
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(4)
        findings.forEach { it.message.shouldContain("java.lang.Thread.join") }
    }

    test("flags wait with zero to two arguments on any receiver") {
        val code = """
            suspend fun run(lock: Any) {
                Suspendo.workflow(id, journal) {
                    lock.wait()
                    lock.wait(100)
                    lock.wait(100, 5)
                    lock.wait(100, 5, 3)
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(3)
        findings.forEach { it.message.shouldContain("java.lang.Object.wait") }
    }

    test("does not flag the same calls inside step { } or outside workflow { }") {
        val insideStep = """
            import kotlinx.coroutines.runBlocking
            import java.util.concurrent.TimeUnit

            suspend fun run(thread: Thread, lock: Any) {
                Suspendo.workflow(id, journal) {
                    step("inside-step") {
                        runBlocking { }
                        Thread.sleep(100)
                        TimeUnit.SECONDS.sleep(1)
                        thread.join()
                        lock.wait()
                    }
                }
            }
        """.trimIndent()

        val outsideWorkflow = """
            import kotlinx.coroutines.runBlocking
            import java.util.concurrent.TimeUnit

            suspend fun helper(thread: Thread, lock: Any) {
                runBlocking { }
                Thread.sleep(100)
                TimeUnit.SECONDS.sleep(1)
                thread.join()
                lock.wait()
            }
        """.trimIndent()

        lint(insideStep).shouldBeEmpty()
        lint(outsideWorkflow).shouldBeEmpty()
    }

    test("does not flag suspend Job.join - it suspends the coroutine instead of parking the worker") {
        val code = """
            suspend fun run(job: Job) {
                Suspendo.workflow(id, journal) {
                    job.join()
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("@Suppress(\"BlockingCallInWorkflow\") silences findings for the annotated scope") {
        val code = """
            import kotlinx.coroutines.runBlocking

            @Suppress("BlockingCallInWorkflow")
            suspend fun suppressedWorkflow() {
                Suspendo.workflow(id, journal) {
                    runBlocking { }
                    Thread.sleep(100)
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("active=false disables the rule") {
        val code = """
            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    runBlocking { }
                }
            }
        """.trimIndent()

        val rule = BlockingCallInWorkflow(TestConfig("active" to false))
        rule.active.shouldBeFalse()
        rule.lint(code).shouldBeEmpty()
    }

    test("ignoredCalls suppresses by FQN or short suffix without hiding other findings") {
        val config = TestConfig(
            "ignoredCalls" to listOf("java.lang.Thread.sleep", "runBlocking"),
        )
        val code = """
            import kotlinx.coroutines.runBlocking

            suspend fun run(thread: Thread, lock: Any) {
                Suspendo.workflow(id, journal) {
                    runBlocking { }
                    Thread.sleep(100)
                    lock.wait()
                }
            }
        """.trimIndent()

        val findings = BlockingCallInWorkflow(config).lint(code)
        findings.shouldHaveSize(1)
        findings.single().message.shouldContain("java.lang.Object.wait")
    }
})
