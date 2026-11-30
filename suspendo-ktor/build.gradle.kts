plugins {
    kotlin("jvm")
    id("io.gitlab.arturbosch.detekt")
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

    testImplementation("io.ktor:ktor-server-test-host:3.6.2")
    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
