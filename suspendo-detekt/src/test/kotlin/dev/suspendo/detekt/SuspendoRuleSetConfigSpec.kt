package dev.suspendo.detekt

import io.github.detekt.tooling.api.DetektProvider
import io.github.detekt.tooling.api.spec.ProcessingSpec
import io.github.detekt.tooling.api.spec.RulesSpec
import io.gitlab.arturbosch.detekt.api.Config
import io.gitlab.arturbosch.detekt.api.RuleSetProvider
import io.gitlab.arturbosch.detekt.api.UnstableApi
import io.gitlab.arturbosch.detekt.test.TestConfig
import io.gitlab.arturbosch.detekt.test.lint
import io.gitlab.arturbosch.detekt.test.yamlConfig
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.nio.file.Files
import java.nio.file.Path
import java.util.ServiceLoader

/**
 * Verifies [SuspendoRuleSetProvider] SPI discovery, bundled `config/config.yml`
 * validation, active-by-default semantics, `@Suppress`, `ignoredCalls`, and an
 * end-to-end Detekt engine run against an inline fixture file.
 */
class SuspendoRuleSetConfigSpec : FunSpec({

    @OptIn(UnstableApi::class)
    fun runDetektOnFixture(fixtureCode: String, configYaml: String): List<String> {
        val dir: Path = Files.createTempDirectory("suspendo-detekt-fixture")
        return try {
            val sourceFile = dir.resolve("SampleWorkflow.kt")
            val configFile = dir.resolve("detekt.yml")
            Files.writeString(sourceFile, fixtureCode)
            Files.writeString(configFile, configYaml)

            val spec = ProcessingSpec {
                project {
                    basePath = dir
                    inputPaths = listOf(sourceFile)
                }
                config {
                    useDefaultConfig = true
                    shouldValidateBeforeAnalysis = true
                    configPaths = listOf(configFile)
                }
                extensions {
                    disableDefaultRuleSets = true
                }
                rules {
                    maxIssuePolicy = RulesSpec.MaxIssuePolicy.AllowAny
                }
            }
            val result = DetektProvider.load().get(spec).run()
            result.error.shouldBeNull()
            result.container?.findings?.get(SuspendoRuleSetProvider.RULE_SET_ID).orEmpty().map { it.message }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    test("SuspendoRuleSetProvider registers via ServiceLoader under rule set id 'suspendo'") {
        val providers = ServiceLoader.load(RuleSetProvider::class.java).toList()
        val provider = providers.singleOrNull { it.ruleSetId == SuspendoRuleSetProvider.RULE_SET_ID }
        provider.shouldNotBeNull()
        val ruleSet = provider.instance(Config.empty)
        ruleSet.id shouldBe "suspendo"
        ruleSet.rules.shouldHaveSize(3)
        ruleSet.rules[0].ruleId shouldBe "NonDeterministicCallInWorkflow"
        ruleSet.rules[1].ruleId shouldBe "BlockingCallInWorkflow"
        ruleSet.rules[2].ruleId shouldBe "PrintlnInWorkflow"
    }

    test("rules are active by default and respect active=false") {
        NonDeterministicCallInWorkflow(Config.empty).active.shouldBeTrue()
        NonDeterministicCallInWorkflow(TestConfig("active" to false)).active.shouldBeFalse()
        BlockingCallInWorkflow(Config.empty).active.shouldBeTrue()
        BlockingCallInWorkflow(TestConfig("active" to false)).active.shouldBeFalse()
        PrintlnInWorkflow(Config.empty).active.shouldBeTrue()
        PrintlnInWorkflow(TestConfig("active" to false)).active.shouldBeFalse()

        val bundled = yamlConfig("config/config.yml")
        val ruleSetConfig = bundled.subConfig(SuspendoRuleSetProvider.RULE_SET_ID)
        NonDeterministicCallInWorkflow(ruleSetConfig).active.shouldBeTrue()
        BlockingCallInWorkflow(ruleSetConfig).active.shouldBeTrue()
        PrintlnInWorkflow(ruleSetConfig).active.shouldBeTrue()
    }

    test("ignoredCalls config suppresses matching calls by FQN or short suffix without hiding others") {
        val config = TestConfig(
            "ignoredCalls" to listOf("System.currentTimeMillis", "kotlinx.coroutines.delay"),
        )
        val code = """
            import java.util.UUID
            import kotlinx.coroutines.delay

            suspend fun run() {
                Suspendo.workflow(id, journal) {
                    System.currentTimeMillis()
                    delay(100)
                    UUID.randomUUID()
                }
            }
        """.trimIndent()

        val findings = NonDeterministicCallInWorkflow(config).lint(code)
        findings.shouldHaveSize(1)
        findings.single().message.shouldContain("java.util.UUID.randomUUID")
    }

    test("@Suppress annotation silences findings for the annotated scope") {
        val code = """
            import java.time.Instant

            @Suppress("NonDeterministicCallInWorkflow")
            suspend fun suppressedWorkflow() {
                Suspendo.workflow(id, journal) {
                    Instant.now()
                }
            }
        """.trimIndent()

        NonDeterministicCallInWorkflow().lint(code).shouldBeEmpty()
    }

    test("end-to-end detekt engine loads plugin via SPI, validates config, and flags workflow fixture") {
        val fixture = """
            package example

            import java.time.Instant
            import kotlinx.coroutines.delay

            suspend fun orderWorkflow() {
                Suspendo.workflow(id, journal) {
                    val started = Instant.now()
                    delay(500)
                    step("charge") {
                        Instant.now().toString()
                    }
                }
            }
        """.trimIndent()

        val defaultMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
            """.trimIndent(),
        )
        defaultMessages.shouldHaveSize(2)
        defaultMessages[0].shouldContain("java.time.Instant.now")
        defaultMessages[1].shouldContain("kotlinx.coroutines.delay")

        val ignoredDelayMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  NonDeterministicCallInWorkflow:
                    active: true
                    ignoredCalls:
                      - delay
            """.trimIndent(),
        )
        ignoredDelayMessages.shouldHaveSize(1)
        ignoredDelayMessages.single().shouldContain("java.time.Instant.now")

        val disabledMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  NonDeterministicCallInWorkflow:
                    active: false
            """.trimIndent(),
        )
        disabledMessages.shouldBeEmpty()
    }

    test("end-to-end detekt engine flags runBlocking in a workflow body and respects BlockingCallInWorkflow config") {
        val fixture = """
            package example

            import kotlinx.coroutines.runBlocking

            suspend fun orderWorkflow() {
                Suspendo.workflow(id, journal) {
                    runBlocking { step("charge") { } }
                    step("persist") { }
                }
            }
        """.trimIndent()

        val defaultMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
            """.trimIndent(),
        )
        defaultMessages.shouldHaveSize(1)
        defaultMessages.single().shouldContain("kotlinx.coroutines.runBlocking")
        defaultMessages.single().shouldContain("deadlock")

        val ignoredRunBlockingMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  BlockingCallInWorkflow:
                    active: true
                    ignoredCalls:
                      - runBlocking
            """.trimIndent(),
        )
        ignoredRunBlockingMessages.shouldBeEmpty()

        val disabledMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  BlockingCallInWorkflow:
                    active: false
            """.trimIndent(),
        )
        disabledMessages.shouldBeEmpty()
    }

    test("end-to-end detekt engine flags stdout writes in a workflow body and respects PrintlnInWorkflow config") {
        val fixture = """
            package example

            import java.time.Instant
            import kotlinx.coroutines.delay

            suspend fun orderWorkflow() {
                Suspendo.workflow(id, journal) {
                    val started = Instant.now()
                    delay(500)
                    println("order " + started)
                    System.err.println("engine booted")
                    step("charge") {
                        Instant.now().toString()
                    }
                }
            }
        """.trimIndent()

        val defaultMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
            """.trimIndent(),
        )
        defaultMessages.shouldHaveSize(4)
        defaultMessages[0].shouldContain("java.time.Instant.now")
        defaultMessages[1].shouldContain("kotlinx.coroutines.delay")
        defaultMessages[2].shouldContain("kotlin.io.println")
        defaultMessages[3].shouldContain("java.lang.System.err.println")

        val ignoredPrintlnMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  PrintlnInWorkflow:
                    active: true
                    ignoredCalls:
                      - kotlin.io.println
            """.trimIndent(),
        )
        ignoredPrintlnMessages.shouldHaveSize(3)
        ignoredPrintlnMessages[2].shouldContain("java.lang.System.err.println")

        val noSystemStreamsMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  PrintlnInWorkflow:
                    flagsSystemStreams: false
            """.trimIndent(),
        )
        noSystemStreamsMessages.shouldHaveSize(3)
        noSystemStreamsMessages[2].shouldContain("kotlin.io.println")

        val disabledMessages = runDetektOnFixture(
            fixtureCode = fixture,
            configYaml = """
                config:
                  validation: true
                  warningsAsErrors: true
                suspendo:
                  PrintlnInWorkflow:
                    active: false
            """.trimIndent(),
        )
        disabledMessages.shouldHaveSize(2)
        disabledMessages[0].shouldContain("java.time.Instant.now")
        disabledMessages[1].shouldContain("kotlinx.coroutines.delay")
    }
})
