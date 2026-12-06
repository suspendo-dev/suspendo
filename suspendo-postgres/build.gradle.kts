import org.gradle.api.tasks.testing.TestDescriptor
import org.gradle.api.tasks.testing.TestResult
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
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")
    // Embedded-first: ship the JDBC driver so adding this module is enough to
    // talk to Postgres. Pooling stays a host-app concern — the journal takes a
    // javax.sql.DataSource and owns no pool (see the module README).
    api("org.postgresql:postgresql:42.7.15")

    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
    // Integration tests build a real pooled DataSource against Testcontainers
    // Postgres; requires a local Docker daemon (see module README).
    testImplementation("com.zaxxer:HikariCP:7.1.0")
    testImplementation("org.testcontainers:testcontainers:1.21.4")
    testImplementation("org.testcontainers:postgresql:1.21.4")

    // dogfooding: the status-counts capability contract (issue #20) subclasses
    // the shared spec base from the testkit
    testImplementation(project(":suspendo-test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
    testLogging {
        events("FAILED", "SKIPPED")
    }
    // One total line per test run: makes the count visible in CI logs, so a
    // Docker-less runner cannot silently skip the Testcontainers specs.
    afterSuite(
        KotlinClosure2<TestDescriptor, TestResult, Unit>({ desc, result ->
            if (desc.parent == null) {
                println(
                    "TEST SUMMARY ${desc.displayName}: ${result.resultType} — " +
                        "${result.testCount} tests, ${result.successfulTestCount} passed, " +
                        "${result.failedTestCount} failed, ${result.skippedTestCount} skipped",
                )
                // Second safety net (issue #187): where Docker is required, a
                // silent skip must fail the build instead of passing green.
                // ~221 tests run with Docker today; if fewer than 150 ran while
                // SUSPENDO_REQUIRE_DOCKER is set, the specs did not run.
                val minTests = 150
                if (System.getenv("SUSPENDO_REQUIRE_DOCKER") == "true" && result.testCount < minTests) {
                    throw GradleException(
                        "SUSPENDO_REQUIRE_DOCKER is set: expected at least $minTests tests, but only " +
                            "${result.testCount} ran (${result.successfulTestCount} passed, " +
                            "${result.failedTestCount} failed, ${result.skippedTestCount} skipped)",
                    )
                }
            }
        }),
    )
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
