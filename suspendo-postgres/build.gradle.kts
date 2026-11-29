plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":suspendo-core"))
    // M1: journal implementation on Postgres (design notes, D3) — pending
}
