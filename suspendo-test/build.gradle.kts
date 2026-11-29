plugins {
    kotlin("jvm")
}

dependencies {
    api(project(":suspendo-core"))
    // M1: testkit — virtual time, crash injection (roadmap) — pending
}
