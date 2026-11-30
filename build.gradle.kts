plugins {
    kotlin("jvm") version "2.4.21" apply false
    kotlin("plugin.serialization") version "2.4.21" apply false
    id("io.gitlab.arturbosch.detekt") version "1.23.8" apply false
}

// Publishable modules of M1. `suspendo-test` stays internal until its testkit
// API stabilizes.
val publishedModules = setOf("suspendo-core", "suspendo-postgres", "suspendo-ktor")

// Maven Local bootstrap (no artifacts are published to a remote repository
// yet): ./gradlew publishToMavenLocal produces dev.suspendo:<module>:0.0.1-SNAPSHOT
// so standalone projects — e.g. the examples repository — can depend on the
// library before the first release.
subprojects {
    if (name in publishedModules) {
        group = "dev.suspendo"
        version = "0.0.1-SNAPSHOT"
        // Deferred: the Java component exists only once the module's own
        // build script has applied the Kotlin JVM plugin.
        plugins.withId("org.jetbrains.kotlin.jvm") {
            apply(plugin = "maven-publish")

            extensions.configure<PublishingExtension>("publishing") {
                publications.create<MavenPublication>("maven") {
                    from(components["java"])
                }
            }
        }
    }
}
