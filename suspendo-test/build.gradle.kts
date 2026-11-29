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
    // M1: testkit — virtual time, crash injection (roadmap) — pending
}
