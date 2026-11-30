plugins {
    kotlin("jvm")
    // Kapt drives JMH's annotation processor over the Kotlin benchmark sources
    // (jmh-generator-annprocess is a javac processor — it cannot read Kotlin
    // sources directly). No version: the Kotlin plugin family ships as one
    // artifact, already on the build classpath from the root declaration —
    // same mechanism suspendo-core uses for plugin.serialization.
    kotlin("kapt")
    id("io.gitlab.arturbosch.detekt")
}

detekt {
    buildUponDefaultConfig = true
    config.setFrom(rootProject.files("config/detekt/detekt.yml"))
}

dependencies {
    // Benchmarks use the journal protocol only (issue #38): the interface,
    // the three shipped backends and the testkit InMemory baseline — no
    // engine internals.
    implementation(project(":suspendo-core"))
    implementation(project(":suspendo-test"))
    implementation(project(":suspendo-sqlite"))
    implementation(project(":suspendo-postgres"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.11.0")

    // JMH 1.37 — latest stable (verified on Maven Central, 2026-11-30).
    implementation("org.openjdk.jmh:jmh-core:1.37")
    kapt("org.openjdk.jmh:jmh-generator-annprocess:1.37")

    // Postgres backend wiring inside the benchmark JVM: one Testcontainers
    // Postgres per trial (per fork), pooled the way a host app would wire it.
    implementation("com.zaxxer:HikariCP:7.1.0")
    implementation("org.testcontainers:postgresql:1.21.4")
}

/**
 * Runs the whole annotated suite — every benchmark x backend x parameter with
 * the committed defaults (3 forks x (3 warmup + 3 measurement) x 5s) — or, with
 * `-PjmhArgs="<jmh args>"`, just the requested subset, e.g.
 *   ./gradlew :suspendo-bench:jmhRun -PjmhArgs="-p backend=postgres"
 * A plain `org.openjdk.jmh.Main` JavaExec (no extra plugin): the generated
 * benchmark list from kapt is on the runtime classpath, and the forked JMH
 * JVMs inherit it, so Testcontainers/HikariCP work inside the forks.
 */
tasks.register<JavaExec>("jmhRun") {
    group = "verification"
    description = "Runs the JMH benchmarks; pass JMH args via -PjmhArgs=\"<args>\"."
    mainClass.set("org.openjdk.jmh.Main")
    classpath = sourceSets.main.get().runtimeClasspath
    val requested = (project.findProperty("jmhArgs") as String?)
        ?.split(Regex("\\s+"))
        ?.filter { it.isNotBlank() }
        .orEmpty()
    if (requested.isNotEmpty()) args(requested)
}
