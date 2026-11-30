plugins {
    kotlin("jvm")
    // Codegen for the admin routes' @Serializable JSON DTOs (issue #28).
    kotlin("plugin.serialization")
    id("io.gitlab.arturbosch.detekt")
    id("com.vanniktech.maven.publish")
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

    testImplementation("io.ktor:ktor-server-test-host:3.6.2")
    // The testkit InMemoryJournal is RunListing-capable — the capable-journal
    // side of the admin route tests.
    testImplementation(project(":suspendo-test"))
    testImplementation("io.kotest:kotest-runner-junit5:6.2.7")
    testImplementation("io.kotest:kotest-assertions-core:6.2.7")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}
