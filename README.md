# Suspendo

> Durable execution for Kotlin — suspend a step, survive a crash.

**Status: design phase (pre-alpha).** No releases yet — see [docs/](docs/) for the
landscape analysis, design notes and roadmap.

## What it is

Suspendo is an **embedded, coroutine-native durable execution library** for Kotlin:
your long-running work is split into `suspend` steps, every completed step is
journaled, and after a crash the workflow resumes from exactly where it stopped —
completed steps are skipped, not re-run.

- **Coroutine-native**: steps are `suspend` functions — no thread pools to size,
  no blocking, no annotation processors required.
- **Embedded**: state lives in your existing Postgres. No orchestrator cluster,
  no sidecar, no control plane to babysit.
- **Ktor-first**: worker lifecycle plugs into application startup/shutdown
  (drain-aware), metrics via Micrometer.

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

*(API sketch — not final, see docs/design-notes.md)*

## Why

A [landscape review](docs/landscape.md) (verified 2026-11-28) found no
Kotlin-native durable execution library: Temporal has no coroutine support,
DBOS/JobRunr/Restate ship Java-idiomatic SDKs (annotations, blocking lambdas,
dedicated thread pools). Suspendo takes the coroutine model as the primary
abstraction instead of bolting it on.

## Modules (planned)

| Module | Purpose |
|---|---|
| `suspendo-core` | workflow/step model, journal protocol, engine, recovery |
| `suspendo-postgres` | journal & lease storage on Postgres |
| `suspendo-ktor` | Ktor plugin: worker lifecycle, drain-aware shutdown |
| `suspendo-micrometer` | gauges: active/in-flight/failed workflows |
| `suspendo-test` | testkit with virtual time and fault injection |

## Roadmap

See [docs/roadmap.md](docs/roadmap.md). Next milestone: **M1 — minimal durable
core** (journal protocol, step engine, recovery, retries, durable sleep).

## License

[Apache-2.0](LICENSE).
