import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("io.gitlab.arturbosch.detekt")
    jacoco
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation(kotlin("test"))
    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")

    // TimerPollerSpec drives the scan loop on a virtual-time scheduler
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")

    // dogfooding: the journal contract spec subclasses the shared testkit base
    testImplementation(project(":suspendo-test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    // coverage report after every test run; XML consumed by CI
    finalizedBy("jacocoTestReport", "jacocoTestCoverageVerification")
}

// CI coverage gate. Calibrated 2026-11-30 at 0.40 line coverage while M1
// scaffolding lands (data-class and enum synthetic members count as lines —
// measured honestly by JaCoCo). Raise towards 0.70 during M1 — never lower
// to make a PR pass.
// NOTE: Kover 0.9 was evaluated first; its aggregation DSL is not ready for
// this stack (Kotlin 2.4 + Gradle 9) — revisit when its docs stabilize.
tasks.named<JacocoCoverageVerification>("jacocoTestCoverageVerification") {
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.40".toBigDecimal()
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
