import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    kotlin("jvm")
    id("io.gitlab.arturbosch.detekt")
    id("com.vanniktech.maven.publish")
    jacoco
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
}

dependencies {
    api(project(":suspendo-core"))
    // The console is the admin routes' sibling (design notes D25): it mounts
    // into the same Application the Suspendo plugin lives on and exposes the
    // Ktor plugin types in its public API, so suspendo-ktor is `api` — the
    // same reasoning as suspendo-ktor's own api(ktor-server-core); core
    // arrives transitively through it.
    api(project(":suspendo-ktor"))
    // The opt-in typed result peek registrations (design notes D25 surface 4)
    // carry `KSerializer` in their public API (StepResultPeek) — the same
    // public-surface posture suspendo-core's StepCodec has; the minimal
    // core artifact, version-matched to core's serialization-json.
    api("org.jetbrains.kotlinx:kotlinx-serialization-core:1.13.0")
    // The kotlinx.html DSL — the one new dependency D25 allows (pure JVM,
    // no JavaScript toolchain). Internal: no public symbol leaks html types.
    implementation("io.ktor:ktor-server-html-builder:3.6.3")

    testImplementation("io.ktor:ktor-server-test-host:3.6.3")
    // The testkit InMemoryJournal is RunListing- and RunQuery-capable.
    testImplementation(project(":suspendo-test"))
    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // coverage report after every test run; XML consumed by CI
    finalizedBy("jacocoTestReport", "jacocoTestCoverageVerification")
}

// Same gate as suspendo-core (floor 0.80 in issue #56; never lower to make a
// PR pass).
tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.named("check") {
    dependsOn("jacocoTestCoverageVerification")
}

tasks.named<JacocoReport>("jacocoTestReport") {
    reports {
        xml.required = true
        html.required = true
    }
}
