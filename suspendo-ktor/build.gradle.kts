plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":suspendo-core"))
    // M1: Ktor plugin — worker lifecycle, drain-aware shutdown (design notes, D6) — pending
}
