# Suspendo

> Durable execution for Kotlin — suspend a step, survive a crash.

[![CI](https://github.com/suspendo-dev/suspendo/actions/workflows/ci.yml/badge.svg)](https://github.com/suspendo-dev/suspendo/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.suspendo-dev/suspendo-core)](https://central.sonatype.com/artifact/io.github.suspendo-dev/suspendo-core)

**Status: v0.11.0 on Maven Central** (`io.github.suspendo-dev:suspendo-core`).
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
val journal = PostgresJournal(dataSource)

Suspendo.workflow(WorkflowId("order-fulfillment"), journal) {
    val order  = step<Order>("fetch")  { repo.load(orderId) } // typed step: journaled as JSON, decoded back on replay
    val charge = step<Charge>("charge", retry = Backoff.exponential()) { stripe.charge(order) }
    delayUntil("remind", java.time.Duration.ofHours(24))
    step("notify") { mailer.send(order, "paid: $charge"); null } // raw steps keep the String? payload
}
// crash anywhere → restart the process → completed steps are skipped,
// execution resumes at the failed one
```

*(Illustrative sketch — the runnable walk-through is the [getting-started guide](https://suspendo-dev.github.io/suspendo-docs/getting-started/); the [design notes](https://suspendo-dev.github.io/suspendo-docs/design-notes/) explain how it works.)*

## Quickstart

Requires JDK 21. Declare the dependency from Maven Central — no bootstrap needed:

```kotlin
repositories {
    mavenCentral()
}

dependencies {
    implementation("io.github.suspendo-dev:suspendo-core:0.11.0")
    implementation("io.github.suspendo-dev:suspendo-postgres:0.11.0") // pulls in suspendo-core + the Postgres JDBC driver
    implementation("io.github.suspendo-dev:suspendo-ktor:0.11.0")    // pulls in suspendo-core + ktor-server-core
}
```

Point a `PostgresJournal` at a pooled `DataSource`. Its schema ships in the jar as classpath migration resources (`db/V1` through `db/V13`) that you apply in order — Postgres is never auto-migrated, while `SqliteJournal` provisions and upgrades itself. Then run your first workflow: the full walk-through is in the [getting-started guide](https://suspendo-dev.github.io/suspendo-docs/getting-started/).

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
| `suspendo-core` | workflow/step model (raw and typed steps), journal protocol, engine, recovery, schedules, signals, updates, update-with-start, events, side effects, queues with priority/rate-limit/depth controls and operator pause/resume, retention, the per-step schema guardrails, the read-only run-snapshot query API, the side-effect known-failure predicate | 0.11.0 |
| `suspendo-postgres` | journal & lease storage on Postgres | 0.11.0 |
| `suspendo-sqlite` | journal backend for tests and small deployments | 0.11.0 |
| `suspendo-ktor` | Ktor plugin: worker lifecycle, drain-aware shutdown, admin routes (runs, queues, schedules with backfill and delete, side effects, retention), timers, schedules, signals, queues, retention | 0.11.0 |
| `suspendo-console` | embedded web console: opt-in Ktor plugin, server-rendered HTML over the admin capabilities, bring-your-own-auth | unreleased — ships in 0.12.0 |
| `suspendo-micrometer` | Micrometer gauges and timers: journal step counts by status (`RUNNING` / `COMPLETED` / `FAILED`), unknown side effects, queue depth and dead-letter counts, retention, a step-duration histogram | 0.11.0 |
| `suspendo-detekt` | detekt rule set: flags non-deterministic, blocking, and stdout-writing calls in workflow bodies | 0.11.0 |
| `suspendo-spring` / `suspendo-spring-boot-starter` | Spring worker host + Boot autoconfiguration + health + pollers (schedules, signals, queues, retention) + opt-in admin endpoints | 0.11.0 |
| `suspendo-test` | testkit with virtual time and fault injection | 0.11.0 |
| `suspendo-bench` | JMH journal-throughput benchmarks | internal |

Runnable examples live in the separate
[suspendo-dev/examples](https://github.com/suspendo-dev/examples) repo:
`ktor-postgres` and `spring-postgres` (the order workflow on a real Postgres
via docker-compose), `sqlite-quickstart` (no server, no Docker),
`approval-gate` (human-in-the-loop via signals), `queue-worker` (HTTP
producer and embedded durable consumer in one app), `update-roundtrip`
(`sendUpdate` from HTTP, `awaitUpdateOrNull` in the workflow) and
`events-pipeline` (`publishEvent` progress with crash-safe resume).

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
| `pollScan`, K = 1000 (read-only) | 9,153 ± 482 scans/s | 1,320 ± 56 scans/s | 1,140 ± 40 scans/s |

`completeStep` is the full per-step durability cost (the running mark plus the
completion); `scheduleTimer` is a single write. The Postgres scenario needs a
local Docker daemon.

## Roadmap

See the [roadmap](https://suspendo-dev.github.io/suspendo-docs/roadmap/).
Shipped so far: the durable core and operability (0.1.0), robustness and
reach (0.2.0), scheduled workflows, signals and exactly-once side effects
(0.3.0), durable queues with resolution ops (0.4.0), the queue failure
policy, `enqueueAndAwait` and updates-with-result (0.5.0), journal
retention with the guarded replay start, the queue operator surface, and
the testkit as a published artifact (0.6.0), outbound workflow events
(0.7.0), queue controls — priority, rate limits, bounded depth (0.8.0),
the correctness release (0.8.1), the queue lifecycle & run-fencing
release (0.9.0), and the public-API consistency release — Duration twins,
typed steps, aligned Micrometer capability exceptions (0.10.0). The 0.11.0
train adds the workflow-versioning guardrails ([D10 v2](https://suspendo-dev.github.io/suspendo-docs/workflow-versioning/)):
every step completion records a per-step schema hash, and the replay-time
`SchemaMismatchPolicy` check (warn by default, with `FAIL_FAST` and `IGNORE`
opt-ins) surfaces payload drift before it reaches downstream steps. The 0.12.0
train adds the D24 read surface ([D24](https://suspendo-dev.github.io/suspendo-docs/design-notes/)):
the read-only run snapshot — `Suspendo.queryRun` answers one typed per-run
view (header, payload-less step rows, pending timers, open waits), and
`Suspendo.readStepResult<T>` reads one typed step result — never touching the
run header, so dashboard polls cannot reset the retention clock;
`Suspendo.sendUpdateWithStart`, the update that starts an unstarted run,
buffers into a running one, and never restarts a finished one; and the
embedded web console ([web console](https://suspendo-dev.github.io/suspendo-docs/console/),
[D25](https://suspendo-dev.github.io/suspendo-docs/design-notes/)) — an
opt-in Ktor plugin serving server-rendered HTML with no JavaScript over the
same operator capabilities the admin routes read, guarded by your own
middleware because it ships no auth of its own. The same train grows the
operator surface: queue pause/resume, schedule delete and backfill routes,
opt-in admin endpoints on the Boot starter, a filtered and backend-paged run
listing, the `suspendo.step.duration` histogram, the side-effect known-failure
predicate, and two more detekt rules.

## License

[MIT](LICENSE). (Versions 0.1.0–0.3.0 were published under Apache-2.0.)

## Changelog

See [CHANGELOG.md](CHANGELOG.md) for what landed in each release.
