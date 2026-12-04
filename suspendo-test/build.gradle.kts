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

    // The testkit ships Kotest spec bases (AbstractJournalContract): consumers
    // compile against Kotest types, so Kotest rides on the api configuration.
    api("io.kotest:kotest-runner-junit5:6.2.7")
    api("io.kotest:kotest-assertions-core:6.2.7")

    // runWorkflow drives workflow bodies on a virtual-time scheduler
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.11.0")
    // AbstractJournalContract compares completed payloads by semantic JSON equality (D13)
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.13.0")

    testImplementation(kotlin("test"))
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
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
