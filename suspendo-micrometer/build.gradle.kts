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
    // Journal and MeterRegistry both appear in the public API, so both ride on
    // the api configuration (pattern from suspendo-postgres / suspendo-test).
    api(project(":suspendo-core"))
    api("io.micrometer:micrometer-core:1.18.0")

    // runBlocking bridges the suspend journal API into the gauge's pull model;
    // coroutines stay out of the module's public signature
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")

    // dogfooding: the gauge specs run against the testkit InMemoryJournal,
    // which opts in to the StepStatusCounts capability
    testImplementation(project(":suspendo-test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("FAILED", "SKIPPED")
    }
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
