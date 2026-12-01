import com.vanniktech.maven.publish.MavenPublishBaseExtension

plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.8" apply false
    // Publishing wiring — replaces the hand-rolled `maven-publish` setup that
    // predates the first release. Latest stable:
    // https://github.com/vanniktech/gradle-maven-publish-plugin
    id("com.vanniktech.maven.publish") version "0.37.0" apply false
    id("org.jetbrains.dokka") version "2.3.0"
}

// Publishable modules. `suspendo-test` (testkit API not stabilized yet) and
// `suspendo-micrometer` (API not stabilized yet) stay internal by design.
val publishedModules = setOf(
    "suspendo-core",
    "suspendo-postgres",
    "suspendo-sqlite",
    "suspendo-ktor",
    "suspendo-spring",
    "suspendo-spring-boot-starter",
)

// Maven Central namespace: the GitHub-based group verified through the
// Central Portal (io.github.suspendo-dev). Kotlin packages stay
// `dev.suspendo.*` — only the published GROUP changes; a future
// `dev.suspendo` domain can migrate via relocation POMs.
//
// Maven Local bootstrap until the first release:
// ./gradlew publishToMavenLocal produces
// io.github.suspendo-dev:<module>:0.0.1-SNAPSHOT so standalone projects —
// e.g. the examples repository — can depend on the library.
subprojects {
    if (name in publishedModules) {
        val module = name
        group = "io.github.suspendo-dev"
        version = "0.2.0-SNAPSHOT"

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
                            name.set("The Apache License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                            distribution.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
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
    }
}

dokka {
    moduleName.set("Suspendo")
}

dependencies {
    publishedModules.forEach { dokka(project(":$it")) }
}
