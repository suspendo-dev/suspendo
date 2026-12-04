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
    // Journal types appear in the public API (SuspendoLifecycle.journal) —
    // same reasoning as suspendo-postgres / suspendo-ktor.
    api(project(":suspendo-core"))
    // SmartLifecycle, @Configuration/@Bean and @Value are this module's whole
    // purpose (framework binding); expose spring-context to consumers.
    // Latest stable 6.x on Maven Central (7.x requires a migration — slice 2+).
    api("org.springframework:spring-context:6.2.19")
    // Worker coroutines and the runBlocking drain bridge stay implementation
    // details, out of the module's public signature.
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
    // The retention pruner spec (issue #120) runs against the testkit
    // InMemoryJournal (it opts in to RetentionOps) and its VirtualClock —
    // same dogfooding as suspendo-spring-boot-starter / suspendo-micrometer.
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

// Same gate as suspendo-core (floor raised to 0.80 in issue #56; never lower
// to make a PR pass).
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
