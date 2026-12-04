# Suspendo

> Durable execution for Kotlin — suspend a step, survive a crash.

[![CI](https://github.com/suspendo-dev/suspendo/actions/workflows/ci.yml/badge.svg)](https://github.com/suspendo-dev/suspendo/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.suspendo-dev/suspendo-core)](https://central.sonatype.com/artifact/io.github.suspendo-dev/suspendo-core)

**Status: v0.4.0 on Maven Central** (`io.github.suspendo-dev:suspendo-core`).
See the [documentation site](https://suspendo-dev.github.io/suspendo-docs/) for
the getting-started guide, design notes and roadmap.

## What it is

Suspendo is an **embedded, coroutine-native durable execution library** for Kotlin:
your long-running work is split into `suspend` steps, every completed step is
journaled, and after a crash the workflow resumes from exactly where it stopped —
completed steps are skipped, not re-run.

- **Coroutine-native**: steps are `suspend` functions — no thread pools to size,
  no blocking, no annotation processors required.
- **Embedded**: state lives in your existing Postgres (or SQLite for tests and
  small deployments). No orchestrator cluster, no sidecar, no control plane to
  babysit.
- **Ktor-first, Spring-ready**: worker lifecycle plugs into application
  startup/shutdown (drain-aware) via a Ktor plugin or the Spring integration;
  metrics via Micrometer.

```kotlin
suspendo.workflow("order-fulfillment") {
    val order  = step("fetch")  { repo.load(orderId) }
    val charge = step("charge", retry = Backoff.exponential()) { stripe.charge(order) }
    delayUntil("remind", 24.hours)
    step("notify") { mailer.send(order.email, "paid: ${charge.amount}") }
}
// crash anywhere → restart the process → completed steps are skipped,
// execution resumes at the failed one
```

*(API sketch — not final, see the [design notes](https://suspendo-dev.github.io/suspendo-docs/design-notes/))*

## Quickstart

Declare the dependency from Maven Central — no bootstrap needed:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.suspendo-dev:suspendo-core:0.4.0")
    implementation("io.github.suspendo-dev:suspendo-postgres:0.4.0") // pulls in suspendo-core + the Postgres JDBC driver
    implementation("io.github.suspendo-dev:suspendo-ktor:0.4.0")    // pulls in suspendo-core + ktor-server-core
}
```

Point a `PostgresJournal` at a pooled `DataSource` (its DDL ships in the jar and is applied once — never auto-migrated) and run your first workflow: the full walk-through is in the [getting-started guide](https://suspendo-dev.github.io/suspendo-docs/getting-started/).

### Bleeding edge: build against library main

Working against unreleased `main`? Publish it locally once (`./gradlew publishToMavenLocal` in a checkout of this repository), add `mavenLocal()` to your repositories while you use it, and remove the repository when you switch back to released versions.

## Why Suspendo

A [landscape review](https://suspendo-dev.github.io/suspendo-docs/landscape/)
(verified 2026-11-28) found no Kotlin-native durable execution library.
Suspendo takes the coroutine model as the primary abstraction instead of
bolting it on.

**vs DBOS Transact.** DBOS ships durable workflows on Postgres through a
Java-first SDK: workflows are annotated Java methods, steps run on dedicated
thread pools, and there is no suspend support. In Suspendo a step is a plain
`suspend` function — no annotations, no executor to size, and concurrency is
the coroutine machinery you already use.

**vs Temporal.** Temporal is the dominant enterprise orchestrator, and it
requires running a cluster; its Kotlin module is DSL sugar over the Java SDK,
with coroutines in workflow code officially unsupported. Suspendo is embedded:
the journal lives in your existing Postgres, and there is no control plane to
operate.

## Modules

| Module | Purpose | Status |
|---|---|---|
| `suspendo-core` | workflow/step model, journal protocol, engine, recovery, schedules, signals, side effects, queues | 0.4.0 |
| `suspendo-postgres` | journal & lease storage on Postgres | 0.4.0 |
| `suspendo-sqlite` | journal backend for tests and small deployments | 0.4.0 |
| `suspendo-ktor` | Ktor plugin: worker lifecycle, drain-aware shutdown, admin routes, timers, schedules, signals, queues | 0.4.0 |
| `suspendo-micrometer` | Micrometer gauges: journal step counts by status (`RUNNING` / `COMPLETED` / `FAILED`), unknown side effects | 0.4.0 |
| `suspendo-detekt` | detekt rule set: flags non-deterministic calls in workflow bodies | 0.4.0 |
| `suspendo-spring` / `suspendo-spring-boot-starter` | Spring worker host + Boot autoconfiguration + health + pollers (schedules, signals, queues) | 0.4.0 |
| `suspendo-test` | testkit with virtual time and fault injection | 0.4.0 (internal) |
| `suspendo-bench` | JMH journal-throughput benchmarks | 0.4.0 (internal) |

Runnable examples live in the separate
[suspendo-dev/examples](https://github.com/suspendo-dev/examples) repo —
`ktor-postgres` and `spring-postgres` (the order workflow on a real Postgres
via docker-compose) and `sqlite-quickstart` (no server, no Docker).

## Benchmarks

Journal throughput per operation, measured by the `suspendo-bench` module —
JMH over the journal protocol only, no engine internals.

> **Directional only.** One developer machine: AMD Ryzen 7 7700 (8 cores),
> 31 GiB RAM, Windows 11, JDK 21, Postgres 18 in a Testcontainers container.
> These are not lab numbers or capacity claims — use them to compare backends
> and operation shapes, and run `./gradlew :suspendo-bench:jmhRun` on your own
> hardware for numbers that mean something to you. Full methodology and result
> tables: [benchmarks](https://suspendo-dev.github.io/suspendo-docs/benchmarks/).

| Journal operation | in-memory (testkit baseline) | SQLite (file-backed) | Postgres |
|---|---|---|---|
| `completeStep` — 2 writes, ≈1024-char payload | 5,032,562 ± 371,452 ops/s | 900 ± 9 ops/s | 417 ± 14 ops/s |
| `scheduleTimer` — 1 write | 4,407,327 ± 292,171 ops/s | 1,827 ± 84 ops/s | 1,033 ± 10 ops/s |
| `pollDueTimers` scan, K = 1000 (read-only) | 9,153 ± 482 scans/s | 1,320 ± 56 scans/s | 1,140 ± 40 scans/s |

`completeStep` is the full per-step durability cost (the running mark plus the
completion); `scheduleTimer` is a single write. The Postgres scenario needs a
local Docker daemon.

## Roadmap

See the [roadmap](https://suspendo-dev.github.io/suspendo-docs/roadmap/).
M1 (minimal durable core) and M2 (operability) shipped in 0.1.0; 0.2.0 adds
per-step timeouts, the deleted-step re-claim fix, Spring health indicators
and the Micrometer artifact. Next milestone: **M3 — robustness & reach**
(close-out in progress — see the roadmap page).

## License

[MIT](LICENSE). (Versions 0.1.0–0.3.0 were published under Apache-2.0.)

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for what landed in each release.
