# Roadmap

## M0 — research & design (done)

- [x] Niche selection and landscape review ([landscape.md](landscape.md), verified 2026-11-28)
- [x] Naming: **Suspendo** — collision-checked on GitHub + Maven Central
- [x] Core design bets ([design-notes.md](design-notes.md))

## M1 — minimal durable core

- [ ] Gradle multi-module skeleton (`suspendo-core`, `suspendo-postgres`, `suspendo-ktor`, `suspendo-test`)
- [ ] Core types: `WorkflowId`, `StepStatus`, journal protocol interface
- [ ] Step engine: completed-step lookup → skip / execute → journal (D2)
- [ ] Postgres journal: schema + transactional step completion (D3)
- [ ] Recovery: lease-based adoption of orphaned runs (D5)
- [ ] Retries with backoff per step
- [ ] Durable sleep (`delayUntil`) with timer poller (D4)
- [ ] Ktor plugin: start/stop workers, drain-aware shutdown (D6)
- [ ] Testkit: virtual time, crash injection (kill a worker mid-workflow in tests)
- [ ] Example app: order workflow with a real Postgres (docker-compose)

## M2 — operability

- [ ] Micrometer gauges (active / in-flight / failed workflows)
- [ ] Admin endpoints: list runs, retry/kill a workflow
- [ ] Documentation site + getting-started guide
- [ ] Benchmark: journal throughput per step

## M3 — reach

- [ ] Strict mode / deterministic replay investigation (codegen or compiler plugin)
- [ ] SQLite journal for tests and small deployments
- [ ] KMP evaluation (native workers)
