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
    id("org.jetbrains.dokka") version "2.3.0"
}

// Publishable modules. `suspendo-test` joins as the 9th artifact (#125):
// the testkit is consumer-facing (docs/testkit.md) and its API is carried
// by the contract-spec abstract classes, stable since M1.
val publishedModules = setOf(
    "suspendo-core",
    "suspendo-postgres",
    "suspendo-sqlite",
    "suspendo-ktor",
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
        version = "0.9.0-SNAPSHOT"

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

// Mutation testing (PIT, pitest.org) — per module: the package whose classes
// are mutated and the test-strength floor in percent (`null`: report only).
// `./gradlew pitest` is NOT part of `check`: it runs on the nightly schedule
// and as the release gate (.github/workflows/heavy.yml; AGENTS.md, "CI
// policy"). The floors were measured on 2026-12-06 (0.8.0 plus the 0.8.1
// fixes) minus a five-point margin: core 65, ktor 43, postgres 79, sqlite 69,
// spring 60, micrometer 79, detekt 79. spring-boot-starter was RE-measured at
// 67 after #207: the first measurement's 74 counted two flaky timing kills of
// equivalent mutants (see the #203 classification — its 14 remaining survivors
// are Kotlin-compiler intrinsics and unreachable state-machine paths), and
// #207's tests closed the six genuinely untested gaps, so 62 = 67 − 5. Raise a
// floor when tests improve; never lower one to make a run green — a lowering
// needs a fresh measurement with its reasoning recorded here. `suspendo-test`
// has no floor — its contract classes are exercised by the backends' specs, so
// the mutation score attributed to the module alone is low by construction.
val mutationTargets = mapOf(
    "suspendo-core" to ("dev.suspendo.core" to 60),
    "suspendo-ktor" to ("dev.suspendo.ktor" to 38),
    "suspendo-postgres" to ("dev.suspendo.postgres" to 74),
    "suspendo-sqlite" to ("dev.suspendo.sqlite" to 64),
    "suspendo-spring" to ("dev.suspendo.spring" to 55),
    "suspendo-spring-boot-starter" to ("dev.suspendo.spring.boot" to 62),
    "suspendo-micrometer" to ("dev.suspendo.micrometer" to 74),
    "suspendo-detekt" to ("dev.suspendo.detekt" to 74),
    "suspendo-test" to ("dev.suspendo.test" to null),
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
            targetClasses.set(listOf("${target.first}.*"))
            targetTests.set(listOf("dev.suspendo.*"))
            outputFormats.set(setOf("XML", "HTML"))
            mutators.set(setOf("DEFAULTS"))
            threads.set(maxOf(2, Runtime.getRuntime().availableProcessors() / 2))
            timeoutConstInMillis.set(5_000)
            timestampedReports.set(false)
            exportLineCoverage.set(false)
            verbose.set(false)
            failWhenNoMutations.set(false)
            target.second?.let { testStrengthThreshold.set(it) }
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
