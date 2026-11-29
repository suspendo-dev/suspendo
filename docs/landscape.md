# Landscape: durable execution & background jobs for Kotlin (2026-11)

Verified via GitHub API on 2026-11-28. Conclusion up front: **there is no
Kotlin-native durable execution library** — the JVM segment is filling up fast
with Java-idiomatic SDKs, and the coroutine-first slot is still empty.

## Embedded libraries (Postgres-backed, no orchestrator)

| Project | ★ | Activity | Durable execution | Kotlin story |
|---|---|---|---|---|
| [DBOS Java](https://github.com/dbos-inc/dbos-transact-java) | 250 | active (pushed 2026-11-27) | workflows as annotated Java methods, steps, queues, durable timers, recovery; Postgres | via Java SDK; **no suspend support**, annotations + own thread pools |
| [JobRunr](https://github.com/jobrunr/jobrunr) | 3114 | active; v8 (2026) added "durable executions" (`runStepOnce`, journaled steps), v9 (2026-09) | journaled steps, exactly-once steps, dashboard; Pro tier is commercial | Java lambdas; Kotlin DSL for schedules only |
| [db-scheduler](https://github.com/kagkarlsson/db-scheduler) | 1687 | active | no (persistent scheduling, not journaled steps) | Java |
| [AWS Durable Execution SDK Java](https://github.com/aws/aws-durable-execution-sdk-java) | 28 | new (created 2025-12) | yes, Lambda-bound | Java |
| [Flaxoos extra-ktor-plugins](https://github.com/Flaxoos/extra-ktor-plugins) | 109 | active | no (task scheduling, circuit breakers for Ktor) | KMP |

## External orchestrators / runtimes

| Project | ★ | Model | Kotlin story |
|---|---|---|---|
| [Temporal](https://github.com/temporalio/sdk-java) (sdk-java) | 447 | dominant enterprise orchestrator; requires a cluster | [`temporal-kotlin`](https://github.com/temporalio/sdk-java/tree/master/temporal-kotlin) module is DSL sugar over the Java SDK; coroutines in workflow code officially unsupported (community workarounds) |
| [Restate](https://github.com/restatedev/restate) | 4751 | Rust runtime, single binary / FaaS-style | Java SDK; no dedicated Kotlin SDK |
| [LittleHorse](https://github.com/littlehorse-enterprises/littlehorse) | 402 | JVM orchestration engine; 2026 push: "Business-as-Code", AI agents | via Java SDK |
| TS/Go world: Inngest, Trigger.dev, Upstash Workflow, Hatchet | — | hot segment, not JVM | — |

## Kotlin-native slot: empty

No suspend-first durable execution library exists (no KMP, no coroutine-aware
step semantics anywhere). Coroutine integration in existing tools is
workaround-level. The pattern itself is well documented:
[InfoQ: durable workflows on Postgres](https://www.infoq.com/articles/durable-workflows-postgres),
[Gunnar Morling: durable execution engine on SQLite](https://www.morling.dev/blog/building-durable-execution-engine-with-sqlite),
[microsoft/pg_durable](https://github.com/microsoft/pg_durable).

## Risks & window

- DBOS could ship a Kotlin module for its Java SDK (precedent: Temporal's
  `temporal-kotlin`). Realistic visibility window: ~12–18 months.
- Positioning must be **coroutine-native, embedded, Ktor-first** — not
  "another job queue" and not competing with Temporal on features.

## Naming decision (2026-11-29)

Style: short coined name (Koin/Clikt school). Collision-checked on GitHub +
Maven Central:

| Candidate | Verdict |
|---|---|
| **Suspendo** (lat. "I suspend") — chosen | clean (max ★1, Maven 0) |
| Denuo (lat. "anew") | clean (max ★19, Maven 0) |
| Iterum (lat. "again") | mostly clean (max ★29) |
| Koban (Koin→Koban / Oban→Koban pun) | clean, but narrows positioning to job queues |
| ~~Kontinuity~~ | **dead**: [KonTinuity ★22](https://github.com/kyay10/KonTinuity) already is a Kotlin delimited-continuations library |
| Cairn / Resurgo / Kapsule | crowded / weak / meh |
