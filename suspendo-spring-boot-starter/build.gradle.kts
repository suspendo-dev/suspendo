import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport

plugins {
    kotlin("jvm")
    kotlin("kapt")
    id("io.gitlab.arturbosch.detekt")
    id("com.vanniktech.maven.publish")
    jacoco
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
}

dependencies {
    // Thin aggregation module: one dependency pulls spring (slice 1) + core.
    api(project(":suspendo-spring"))
    // @AutoConfiguration, @ConditionalOnBean and the AutoConfiguration.imports
    // mechanism are this module's whole purpose. Latest stable 3.x on Maven
    // Central (4.x requires a migration — later slice); aligns with
    // suspendo-spring's spring-context 6.2.19 (Boot 3.5.x manages 6.2.x).
    api("org.springframework.boot:spring-boot-autoconfigure:3.5.16")
    // HealthIndicator/Health (issue #50) are actuator types. compileOnly: the
    // indicator bean backs off via @ConditionalOnClass, so consumers without
    // actuator (no health endpoint to serve) are not forced the jar.
    compileOnly("org.springframework.boot:spring-boot-actuator:3.5.16")
    // Opt-in Micrometer auto-binding (issue #66): compileOnly so consumers who
    // do not add suspendo-micrometer are never forced the jar.
    compileOnly(project(":suspendo-micrometer"))

    // Configuration metadata for the `suspendo.*` properties (IDE
    // autocomplete). The processor must run over Kotlin sources, so it needs
    // kapt — the annotationProcessor configuration only hooks javac, which
    // never compiles in a Kotlin-only module.
    kapt("org.springframework.boot:spring-boot-configuration-processor:3.5.16")

    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
    // ApplicationContextRunner for the autoconfiguration conditions; actuator
    // and micrometer for the optional beans (both compileOnly in main sources).
    testImplementation("org.springframework.boot:spring-boot-test:3.5.16")
    testImplementation("org.springframework.boot:spring-boot-actuator:3.5.16")
    testImplementation(project(":suspendo-micrometer"))
    // Queue gauge tests run against the testkit InMemoryJournal, which opts in
    // to the QueueJournal capability (same dogfooding as suspendo-micrometer).
    testImplementation(project(":suspendo-test"))
    // spring-boot-test marks assertj optional, but AssertableApplicationContext
    // (the runner's context type) extends AssertProvider — it must be present
    // for Kotlin to resolve the type at all.
    testImplementation("org.assertj:assertj-core:3.27.7")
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
