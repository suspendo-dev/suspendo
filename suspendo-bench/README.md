# suspendo-bench

JMH throughput benchmarks for the journal backends (issue #38). Benchmarks use
the journal protocol only (`dev.suspendo.core.Journal`) — no engine internals —
so the numbers are the per-operation journal cost a real workflow pays.

| Benchmark | Op measured |
|---|---|
| `completeStep` | one full step completion: `markRunning` + `complete`, cycling a bounded pool of 1M refs |
| `scheduleTimer` | one durable timer scheduled, cycling the same ref pool; due 50ms out (never slept) |
| `pollScan` | one `pollDueTimers` scan over a pre-seeded set of due timers (K = 10, 1000) |

What the write benchmarks measure per backend: at database speeds a trial never
exhausts the 1M-ref pool, so `sqlite` and `postgres` numbers are fresh-step
costs (each step/timer ref is written for the first time, like real work). The
in-memory journal retains every record and runs a trial's worth of ops in
seconds, so it exhausts the pool in warmup: its numbers are the steady-state
ceiling, where `completeStep` hits the terminal-record guard (a completed
outcome is never overwritten) instead of a first write.

Backends: `inmemory` (testkit baseline ceiling), `sqlite` (file-backed, one
fresh temp-dir database per trial), `postgres` (one Testcontainers container
per trial — per JMH fork JVM — pooled with HikariCP and initialized with the
journal DDL from the suspendo-postgres jar). Per-trial containers keep trials
isolated at the cost of a container start per trial; the postgres:18-alpine
image is pulled once and cached by Docker.

## Run

```bash
./gradlew :suspendo-bench:jmhRun                                  # whole suite (committed defaults: 3 forks x 3 x 5s)
./gradlew :suspendo-bench:jmhRun -PjmhArgs="-p backend=postgres"  # one backend
./gradlew :suspendo-bench:jmhRun -PjmhArgs='pollScan.*'           # one scenario (JMH regex)
```

The postgres scenario requires a local Docker daemon. Every benchmark op runs
inside `runBlocking` — the coroutine bridge is measured for all backends
alike; it only matters as a floor for the `inmemory` baseline.

Results are directional (see the Benchmarks page on the docs site), not
marketing numbers.
