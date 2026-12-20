import com.vanniktech.maven.publish.MavenPublishBaseExtension
import info.solidsoft.gradle.pitest.PitestPluginExtension
import io.gitlab.arturbosch.detekt.Detekt
import org.gradle.jvm.toolchain.JavaLanguageVersion
import org.gradle.jvm.toolchain.JavaToolchainService
import org.gradle.language.jvm.tasks.ProcessResources

plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.8" apply false
    // Mutation testing (PIT) — nightly and release gate only, see `mutationTargets`.
    id("info.solidsoft.pitest") version "1.19.0" apply false
    // Publishing wiring — replaces the hand-rolled `maven-publish` setup that
    // predates the first release. Latest stable:
    // https://github.com/vanniktech/gradle-maven-publish-plugin
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("org.jetbrains.dokka") version "2.3.1"
}

// Publishable modules. `suspendo-test` joins as the 9th artifact (#125):
// the testkit is consumer-facing (docs/testkit.md) and its API is carried
// by the contract-spec abstract classes, stable since M1.
// `suspendo-console` joins as the 10th (D25, issue #297): the opt-in web
// console is "a separate published artifact nobody downloads until they
// opt in", and its one new dependency (ktor-server-html-builder) stays on
// the console module alone.
val publishedModules = setOf(
    "suspendo-core",
    "suspendo-postgres",
    "suspendo-sqlite",
    "suspendo-ktor",
    "suspendo-console",
    "suspendo-micrometer",
    "suspendo-spring",
    "suspendo-spring-boot-starter",
    "suspendo-detekt",
    "suspendo-test",
)

// Maven Central namespace: the GitHub-based group verified through the
// Central Portal (io.github.suspendo-dev). Kotlin packages stay
// `dev.suspendo.*` — only the published GROUP changes; a future
// `dev.suspendo` domain can migrate via relocation POMs.
//
// Maven Local bootstrap:
// ./gradlew publishToMavenLocal produces io.github.suspendo-dev:<module>:<version>
// (the `version =` above) so standalone projects — e.g. the examples
// repository — can depend on the library.
subprojects {
    if (name in publishedModules) {
        val module = name
        group = "io.github.suspendo-dev"
        version = "0.12.0-SNAPSHOT"

        apply(plugin = "org.jetbrains.dokka")

        plugins.withId("com.vanniktech.maven.publish") {
            configure<MavenPublishBaseExtension> {
                // Maven Central target + GPG signing requirement. Signing is
                // attached ONLY when the in-memory key configuration is
                // present (release workflow sets it as env vars); without
                // it, publishToMavenLocal and other unsigned publishes never
                // require a signatory — verified 2026-12-01: an unconditional
                // signAllPublications() broke publishToMavenLocal for
                // non-SNAPSHOT versions ("No configured signatory").
                publishToMavenCentral()
                if (providers.environmentVariable("ORG_GRADLE_PROJECT_signingInMemoryKey").isPresent) {
                    signAllPublications()
                }

                pom {
                    // "Suspendo <module>": suspendo-core -> Suspendo Core,
                    // suspendo-spring-boot-starter -> Suspendo Spring Boot Starter.
                    name.set(
                        "Suspendo " + module.removePrefix("suspendo-").split("-")
                            .joinToString(" ") { it.replaceFirstChar(Char::uppercaseChar) },
                    )
                    description.set("Durable execution for Kotlin — suspend a step, survive a crash.")
                    inceptionYear.set("2026")
                    url.set("https://github.com/suspendo-dev/suspendo/")
                    licenses {
                        license {
                            name.set("MIT")
                            url.set("https://opensource.org/licenses/MIT")
                        }
                    }
                    developers {
                        developer {
                            id.set("Inf1um")
                            name.set("Inf1um")
                            email.set("vadimlazuk5@gmail.com")
                            url.set("https://github.com/Inf1um/")
                        }
                    }
                    scm {
                        url.set("https://github.com/suspendo-dev/suspendo/")
                        connection.set("scm:git:git://github.com/suspendo-dev/suspendo.git")
                        developerConnection.set("scm:git:ssh://git@github.com/suspendo-dev/suspendo.git")
                    }
                }
            }
        }

        // Version resource (#209): the `version =` above is the single place
        // the library version lives. `writeVersionProperties` writes it into
        // `generated/version-resource`, and `processResources` packs it as
        // `dev/suspendo/version.properties` into the module's jar — the
        // resource `Suspendo.VERSION` reads from the classpath at first
        // access (falling back to "unknown" when absent). Releases bump only
        // `version =`; no version constant exists in the sources.
        val projectVersion = version.toString()
        val writeVersionProperties = tasks.register("writeVersionProperties") {
            val outputDir = layout.buildDirectory.dir("generated/version-resource")
            outputs.dir(outputDir)
            doLast {
                outputDir.get().file("version.properties").asFile
                    .writeText("version=$projectVersion\n")
            }
        }
        plugins.withId("java") {
            tasks.named<ProcessResources>("processResources") {
                from(writeVersionProperties) {
                    into("dev/suspendo")
                }
            }
        }
    }
}

// One line per module: the package whose classes are mutated, the
// test-strength floor in percent (`null`: report only) and the PIT
// per-mutation timeout in milliseconds.
data class MutationTarget(
    val packageName: String,
    val strengthFloor: Int?,
    val timeoutMillis: Int,
)

// Mutation testing (PIT, pitest.org) — see `MutationTarget` for the columns.
// `./gradlew pitest` is NOT part of `check`: it runs on the nightly schedule
// and as the release gate (.github/workflows/heavy.yml; AGENTS.md, "CI
// policy"). The floors were measured on 2026-12-06 (0.8.0 plus the 0.8.1
// fixes) minus a five-point margin: core 65, ktor 43, sqlite 69,
// spring 60, micrometer 79, detekt 79. Two RE-measurements, both with the
// reasoning recorded: spring-boot-starter 67 after #207 (the first
// measurement's 74 counted two flaky timing kills of equivalent mutants; the
// #203 classification's 14 remaining survivors are Kotlin-compiler intrinsics
// and unreachable state-machine paths; #207's tests closed the six genuinely
// untested gaps; 62 = 67 − 5), and postgres 68 after #202/#225 (the original
// 79 % ran BEFORE #194's payload-column code enlarged the mutant universe and
// under the broken 5 s timeout whose timing kills and false TIMED_OUTs made
// every number suspect; the corrected cold measurement under the shipped
// settings is 68 %, deterministic, survivors identical to the nightly's own
// artifact; 63 = 68 − 5), then postgres 65 after #227 (the survivor
// classification killed the genuinely untested behaviours — the lease
// fail-fast guards, the worker's adopt-failure and heartbeat-cancellation
// contracts, the run-header finalize arm, the payload-retry SQLSTATE gate;
// the clean local measurement under the shipped settings is 70 %, and the
// surviving 239 mutants are argued equivalent class-by-class in the PR;
// 65 = 70 − 5), then spring-boot-starter 65 after #323 (the M19 admin
// endpoints' ~274 mutants had dropped the module to 59 % against the
// unchanged 62 floor, turning the nightly heavy release gate red; the three test
// PRs of that issue pin what was unobserved — the read routes' per-outcome
// JSON bodies, capability arms, and query-parameter branches, the write
// routes' every outcome arm including the capability-missing 501s, and the
// parameter parsers and DTO wire mappings field by field, plus a test that
// serves requests through the autoconfigured router itself; the clean local
// measurement of the merged test branches over this line's parent commit is
// 70 % — 207 of 323 killed, 28 with no coverage, 4 TIMED_OUT — and the
// surviving 88 mutants are the same equivalence families #207 argued:
// Kotlin-compiler Intrinsics null-checks, `runBlocking`'s coroutine
// state-machine plumbing, elvis fallbacks whose parse failures always carry
// a message, and the stdlib `none` fast-path's internal branches;
// 65 = 70 − 5). Raise a
// floor when tests improve; never lower one to make a run green — a lowering
// needs a fresh measurement with its reasoning recorded here. `suspendo-test`
// has no floor — its contract classes are exercised by the backends' specs, so
// the mutation score attributed to the module alone is low by construction.
//
// The timeout is the wall-clock budget for ONE mutant's test run. The
// container-backed module gets a much bigger one than the in-memory 5 s
// (#202): every PIT minion JVM is a fresh process, so `suspendo-postgres`
// starts its Testcontainers Postgres from scratch — on a cold runner that
// includes pulling the image — and 5 s turned the first mutant of every
// minion into a false TIMED_OUT (40 of them in the nightly that failed at
// 67 % against the unchanged 74 % floor). 120 s covers the CI cold start
// (image pull plus first container boot, ~85 s at worst on a runner) with
// margin; measured ladders in genuinely cold runs: 5 s → 40 false
// TIMED_OUT, 20 s → 43, 150 s → 18 (run cancelled), 450 s → 26 (the false
// cold-start verdicts are gone at 450 s — what remains there is the
// unbounded set below, which times out at 5 s just the same).
//
// That unbounded set is why the budget is not bigger: the module carries
// mutants whose covering tests never terminate (loop-condition mutants of
// `PostgresWorker.run`/heartbeat that spin forever; unbounded-wait and
// connection-leak mutants in the journal/queue stores). PIT's timeout
// verdict is correct for them and counts toward the score, but each one
// burns the full budget once per run — at 450 s that alone is ~1.6 h of
// wall clock on the two CI threads and blows `heavy.yml`'s 90-minute job
// cap; at 120 s it is ~26 min. Test-hardening them (bounded waits, close
// fixes) shrinks the burn and is test work, not build work.
// `suspendo-sqlite` starts no containers, but its file-backed specs are
// slow on shared runners too (18 TIMED_OUT in the same nightly), so it
// carries the same value; the in-memory modules keep 5 s.
val mutationTargets = mapOf(
    "suspendo-core" to MutationTarget("dev.suspendo.core", 60, 5_000),
    "suspendo-ktor" to MutationTarget("dev.suspendo.ktor", 38, 5_000),
    "suspendo-postgres" to MutationTarget("dev.suspendo.postgres", 65, 120_000),
    "suspendo-sqlite" to MutationTarget("dev.suspendo.sqlite", 64, 120_000),
    "suspendo-spring" to MutationTarget("dev.suspendo.spring", 55, 5_000),
    "suspendo-spring-boot-starter" to MutationTarget("dev.suspendo.spring.boot", 65, 5_000),
    "suspendo-micrometer" to MutationTarget("dev.suspendo.micrometer", 74, 5_000),
    "suspendo-detekt" to MutationTarget("dev.suspendo.detekt", 74, 5_000),
    "suspendo-test" to MutationTarget("dev.suspendo.test", null, 5_000),
)

subprojects {
    val target = mutationTargets[name] ?: return@subprojects
    pluginManager.apply("info.solidsoft.pitest")
    // The plugin registers its extension once the module has a Java plugin,
    // which the module's own build script applies after this block runs.
    plugins.withId("java") {
        extensions.configure<PitestPluginExtension> {
            pitestVersion.set("1.30.2")
            junit5PluginVersion.set("1.2.3")
            targetClasses.set(listOf("${target.packageName}.*"))
            targetTests.set(listOf("dev.suspendo.*"))
            outputFormats.set(setOf("XML", "HTML"))
            mutators.set(setOf("DEFAULTS"))
            threads.set(maxOf(2, Runtime.getRuntime().availableProcessors() / 2))
            timeoutConstInMillis.set(target.timeoutMillis)
            timestampedReports.set(false)
            exportLineCoverage.set(false)
            verbose.set(false)
            failWhenNoMutations.set(false)
            target.strengthFloor?.let { testStrengthThreshold.set(it) }
        }
    }
}

// Detekt (1.23.8) embeds a Kotlin compiler frontend that accepts JVM targets
// only up to 22. Left to its own wiring, the plugin derives `--jvm-target` and
// `--jdk-home` from the JVM Gradle runs on — so the nightly's experimental
// JDK 25 entry dies inside the first detekt task before any code is analysed
// ("Invalid value (25) passed to --jvm-target", run 47643669462). Pin every
// Detekt task to a provisioned Java 21 launcher — the same toolchain
// provisioning the plugin itself uses for its per-task conventions
// (registerDetektTask), only with the version fixed at 21 instead of the
// current JVM. JDK 25 still compiles and tests the code; only the analysis
// tooling stays on a JVM detekt supports. Delete this block when detekt
// supports newer JVMs.
subprojects {
    plugins.withId("io.gitlab.arturbosch.detekt") {
        plugins.withId("java") {
            val java21Launcher = the<JavaToolchainService>()
                .launcherFor { languageVersion = JavaLanguageVersion.of(21) }
            tasks.withType<Detekt>().configureEach {
                jdkHome.set(java21Launcher.map { it.metadata.installationPath })
                jvmTarget = "21"
            }
        }
    }
}

dokka {
    moduleName.set("Suspendo")
}

dependencies {
    publishedModules.forEach { dokka(project(":$it")) }
}
