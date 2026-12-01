import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    kotlin("jvm")
    // Codegen for the admin routes' @Serializable JSON DTOs (issue #28).
    kotlin("plugin.serialization")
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
    // Plugin DSL types (ApplicationPlugin, install) and the application events
    // are part of this module's public API — expose Ktor to consumers.
    api("io.ktor:ktor-server-core:3.6.2")
    // Admin routes (issue #28): installed by the plugin itself when admin is
    // enabled, so these are implementation details, not exposed API.
    implementation("io.ktor:ktor-server-content-negotiation:3.6.2")
    implementation("io.ktor:ktor-serialization-kotlinx-json:3.6.2")
    // Opt-in metrics { ... } wiring (issue #66): compileOnly so consumers who
    // do not enable metrics are never forced to pull micrometer.
    compileOnly(project(":suspendo-micrometer"))

    testImplementation("io.ktor:ktor-server-test-host:3.6.2")
    // The testkit InMemoryJournal is RunListing- and StepStatusCounts-capable.
    testImplementation(project(":suspendo-test"))
    testImplementation(project(":suspendo-micrometer"))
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
