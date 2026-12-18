package dev.suspendo.detekt

import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.lint
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain

/**
 * Detection coverage for [PrintlnInWorkflow]: bare/FQN/aliased `kotlin.io`
 * `println` / `print`, `System.out` / `System.err` stream calls, the scoping
 * boundaries (`step { }`, outside `workflow { }`, local redefinitions,
 * conflicting imports, `@Suppress`), and the `active` / `ignoredCalls` /
 * `flagsSystemStreams` configuration options.
 */
class PrintlnInWorkflowSpec : FunSpec({

    fun lint(code: String) = PrintlnInWorkflow().lint(code)

    test("flags bare, FQN, and aliased kotlin.io println and print outside step") {
        val code = """
            import kotlin.io.println as log
            import kotlin.io.print as writeRaw

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("one")
                    println()
                    kotlin.io.println("two")
                    log("three")
                    print("four")
                    kotlin.io.print("five")
                    writeRaw("six")
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(7)
        findings[0].message.shouldContain("kotlin.io.println")
        findings[1].message.shouldContain("kotlin.io.println")
        findings[2].message.shouldContain("kotlin.io.println")
        findings[3].message.shouldContain("kotlin.io.println")
        findings[4].message.shouldContain("kotlin.io.print")
        findings[5].message.shouldContain("kotlin.io.print")
        findings[6].message.shouldContain("kotlin.io.print")
        findings.forEach { finding ->
            finding.message.shouldContain("duplicates on every crash replay")
            finding.message.shouldContain("Move into step { } or log outside the workflow")
        }
    }

    test("flags System.out print/println/printf/format and System.err calls, bare and FQN receivers") {
        val code = """
            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    System.out.println("a")
                    System.out.print("b")
                    System.out.printf("%d", 1)
                    System.out.format("%s", "c")
                    java.lang.System.out.println("d")
                    System.err.println("e")
                    System.err.printf("%d", 2)
                    java.lang.System.err.println("f")
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(8)
        findings[0].message.shouldContain("java.lang.System.out.println")
        findings[1].message.shouldContain("java.lang.System.out.print")
        findings[2].message.shouldContain("java.lang.System.out.printf")
        findings[3].message.shouldContain("java.lang.System.out.format")
        findings[4].message.shouldContain("java.lang.System.out.println")
        findings[5].message.shouldContain("java.lang.System.err.println")
        findings[6].message.shouldContain("java.lang.System.err.printf")
        findings[7].message.shouldContain("java.lang.System.err.println")
    }

    test("flags println in nested lambdas and after step exits, but not inside step") {
        val code = """
            suspend fun run(items: List<String>) {
                Suspendo.workflow(id, journal) {
                    items.forEach { item ->
                        println(item)
                    }
                    step("work") {
                        println("inside step runs once per commit")
                    }
                    println("after step, workflow scope again")
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(2)
        findings.forEach { it.message.shouldContain("kotlin.io.println") }
    }

    test("allows stdout writes inside step { } and outside workflow { }") {
        val code = """
            suspend fun run() {
                println("before workflow")
                System.out.println("also outside")
                System.err.println("outside too")
                Suspendo.workflow(id, journal) {
                    step("all-output") {
                        println("inside step")
                        System.out.println("inside step")
                        System.err.println("inside step")
                    }
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("@Suppress(\"PrintlnInWorkflow\") silences findings for the annotated scope") {
        val code = """
            @Suppress("PrintlnInWorkflow")
            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("suppressed")
                    System.out.println("suppressed too")
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("does not flag calls when the file redefines println or print locally") {
        val code = """
            fun println(message: String) {
                System.out.println("local: " + message)
            }

            fun print(message: String) {
                System.err.print(message)
            }

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("uses the local redefinition")
                    print("uses the local redefinition too")
                }
            }
        """.trimIndent()

        lint(code).shouldBeEmpty()
    }

    test("respects a conflicting println import while still flagging the FQN kotlin.io call") {
        val code = """
            import com.example.println

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("resolves to the conflicting import")
                    kotlin.io.println("explicit kotlin.io call")
                }
            }
        """.trimIndent()

        val findings = lint(code)
        findings.shouldHaveSize(1)
        findings.single().message.shouldContain("kotlin.io.println")
    }

    test("rule is active by default and respects active=false") {
        PrintlnInWorkflow().active shouldBe true
        PrintlnInWorkflow(TestConfig("active" to false)).active.shouldBeFalse()
    }

    test("ignoredCalls suppresses matching calls by FQN or dot-delimited suffix") {
        val config = TestConfig(
            "ignoredCalls" to listOf("kotlin.io.println", "System.err.println"),
        )
        val code = """
            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("ignored via exact FQN")
                    System.err.println("ignored via suffix")
                    System.out.println("still flagged")
                }
            }
        """.trimIndent()

        val findings = PrintlnInWorkflow(config).lint(code)
        findings.shouldHaveSize(1)
        findings.single().message.shouldContain("java.lang.System.out.println")
    }

    test("flagsSystemStreams=false silences System.out and System.err findings only") {
        val config = TestConfig("flagsSystemStreams" to false)
        val code = """
            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    println("bare println stays flagged")
                    System.out.println("silenced")
                    System.err.println("silenced")
                }
            }
        """.trimIndent()

        val findings = PrintlnInWorkflow(config).lint(code)
        findings.shouldHaveSize(1)
        findings.single().message.shouldContain("kotlin.io.println")
    }
})
