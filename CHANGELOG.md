# Changelog

All notable changes to Suspendo are documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project adheres to [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## Unreleased

### Added

- **`RunListing` filters and backend-applied pagination** (issue [#287](https://github.com/suspendo-dev/suspendo/issues/287), the D24-reserved [#136](https://github.com/suspendo-dev/suspendo/issues/136) rule applied to the cross-run listing) — `RunListing.runs` gains an optional, defaulted `RunListFilter` (`since`, a keyset cursor on `lastActivityAt` listing only runs **strictly after** it, and `limit`, a positive row cap; a non-positive `limit` fails fast with `IllegalArgumentException` naming the parameter, the `listQueueItems` convention). Both fields are applied **inside the backend query** — `HAVING max(updated_at) > ?` (the last activity is an aggregate, not a column) and `LIMIT ?` on both SQL backends — never by trimming an unbounded result, so a bounded or cursor-filtered listing never materializes more than it answers; filtered listings return the first rows of the same deterministic workflow-id order, which makes `since =` the previous page's own last activity walk the listing without gaps or repeats (pinned by the shared `AbstractRunListingContract` on all three backends with seeded instants, no sleeps). The default `RunListFilter` reproduces the unfiltered answer exactly, so existing calls bind unchanged; the Ktor `GET {basePath}/runs` route gains `?since=` (ISO-8601) and `?limit=` with the queue listing's validation conventions (invalid values respond `400` before the journal is consulted) and deliberately no default page size — the route's pre-#287 unbounded answer is unchanged. The EXPLAIN pins (#242 convention) show every statement variant on the step journal's primary-key index with no sort: the cursor filters the per-group aggregate (no b-tree can pre-filter it) and the limit truncates the scan, so no migration is needed — the existing index covers the grouped scan. SQLite gains the `RunListing` capability itself in this change (it had none; the steps table already carries every column the listing answers).
- **`suspendo.step.duration` Micrometer histogram via an `onStepCompleted` hook** (design notes, M19; issue [#288](https://github.com/suspendo-dev/suspendo/issues/288)) — the first duration histogram, mirroring the schema-mismatch hook-then-binder pattern: `Suspendo.workflow(...)` gains `onStepCompleted: (StepCompletedEvent) -> Unit = {}` carrying the workflow id, step name, duration measured on the engine's injected clock (every retry backoff wait included), and the completing attempt, fired once per **first-run** step completion after the `Completed` outcome is journaled; a replay short-circuits on the completed record before the execution loop and never re-fires, and a failed step (retryable or exhausted) never fires (a failure event is a named follow-up). `SuspendoStepDurationMetrics` (suspendo-micrometer) binds the `suspendo.step.duration` `Timer` and is fed by passing `stepMetrics::onStepCompleted` at the host's workflow call sites (the same host-fed posture as `onSchemaMismatch`/`incrementPruned`; recording before `bindTo` fails fast so no sample is dropped silently). **Cardinality honesty:** step names are user-defined, so the timer is a single untagged histogram by default — no per-step tags; the event carries the step name, so a host wanting its own tagger wraps the handler and records onto its own timers. The knob is exposed in the hosts' existing config shapes: the Ktor plugin's `workflow { onStepCompleted = ... }` (read back through the `SuspendoWorkflowKey` attribute) and the Boot `suspendo.metrics` autoconfiguration (an auto-configured, user-overridable binder bean).
- **Operator pause/resume claim gate for live queues** (issue [#291](https://github.com/suspendo-dev/suspendo/issues/291)) — `QueueJournal.pauseQueue(queueName)` / `resumeQueue(queueName)` (`false` = unknown queue) flip a persisted per-queue flag that `claimNextItem` checks under the backend's existing claim serialization (the Postgres per-queue advisory lock, the SQLite single-writer transaction), so a paused queue claims nothing while in-flight `RUNNING` items finish normally and `QueuePoller` needs no change. Pause gates **dispatch only**: enqueue stays unbounded (`maxDepth` still refuses), and parked (`yieldRetryDelay`) items wait unclaimed while paused. Storage: Postgres `db/V13__queue_pause.sql` — one additive `suspendo_queue_controls(queue_name PK, paused)` table, rerunnable like V6/V7/V10/V11/V12, deliberately not the item table so the flag outlives item churn and exists for empty queues; SQLite provisions the same table in place via the rerunnable resource DDL; the testkit `InMemoryJournal` mirrors it; `QueueJournal.isQueuePaused(queueName)` reads the flag back. Pinned by the shared `AbstractQueuePauseContract` on all three backends (gating while a `RUNNING` item finishes, FIFO-preserving resume, parked waits, unknown-queue `false`, restart survival on the file-backed SQLite and Postgres cases, enqueue-during-pause) and the #243 V13 double-apply spec. The Ktor admin routes and the listing's `paused` field land in the companion routes slice.
- **Queue pause/resume admin routes** (issue [#291](https://github.com/suspendo-dev/suspendo/issues/291)) — under the Ktor `admin { ... }` block, beside the existing queue routes: `POST {basePath}/queues/{queueName}/pause` and `POST {basePath}/queues/{queueName}/resume` drive the journal's dispatch gate (`pauseQueue`/`resumeQueue`) with the schedule-action mapping minus its conflict arm — pause and resume are idempotent, so there is no third state: `202` with `{queueName, action, status}` on the applied write, `404` for a queue not registered on this host (the item listing's rule, checked before the journal is consulted) and again when the journal itself holds no trace of the queue, `501` when the bound journal lacks `QueueJournal`. `GET {basePath}/queues` summaries gain a `paused` field — `isQueuePaused`'s answer — so an operator sees which queues are gated before acting. The journal-side gate and its storage are the companion journal slice.
- **Read-only Spring Boot admin endpoints** (issue [#293](https://github.com/suspendo-dev/suspendo/issues/293)) — the Boot counterpart of the Ktor `admin { ... }` routes, for the Boot apps that would otherwise run a second Ktor server just for the operator views: `GET {basePath}/runs`, `GET {basePath}/runs/{workflowId}`, `GET {basePath}/runs/{workflowId}/snapshot`, `GET {basePath}/queues` (spec domain from the application's `SuspendoQueueSpecs` bean), `GET {basePath}/queues/{queueName}/items?status=&limit=` (`limit` defaulting to 50 and capped at 500, passed down into `listQueueItems` — the backend query applies it, never a post-hoc `take()`), and `GET {basePath}/retention/count?retention=` (the D20 dry run — deletes nothing). A new opt-in `SuspendoAdminAutoConfiguration` in `suspendo-spring-boot-starter` registers one functional MVC `RouterFunction` (spring-webmvc `compileOnly`, so the `@ConditionalOnClass` back-off means consumers without a servlet web stack are never forced the jar), gated on an existing `Journal` bean and `suspendo.admin.enabled=true` (`false` by default — the security-first opt-in mirrors the Ktor `admin { ... }` block; `suspendo.admin.base-path` defaults to `/admin`). Capabilities are bound exactly as the Ktor plugin binds them (`journal as? RunListing` / `RunQuery` / `QueueJournal` / `RetentionOps`): a missing capability answers `501` with a reason naming the interface while the others serve — SQLite (which implements `RunQuery` but no `RunListing`) answers the listing 501 while the snapshot still serves. The JSON DTOs are plain data classes serialized by the application's own Jackson in the Ktor wire conventions (workflow id flattened, enums as names, instants ISO-8601, absent as `null`), with `404` for unknown ids and queues and `400` carrying the Ktor routes' exact message texts for invalid `status`/`limit`/`retention`.
- **Read-only `RunQuery` capability: a typed per-run snapshot and a typed step-result read** (design notes, D24; issue [#277](https://github.com/suspendo-dev/suspendo/issues/277)) — one call answering "which steps completed, which is running, which timers are pending, which waits are open, is the run terminal?" for a caller that is **not** the workflow. `Suspendo.queryRun(journal, workflowId)` returns a `RunSnapshot?` — the run header (`status`, `updatedAt`, and the admin `fence`), payload-less step rows (`RunStepRow`: name, status, attempt, retryable, errorMessage, schemaHash, updatedAt — never the payload), the run's `SCHEDULED` timers with their `dueAt`, and its open `WAITING` signal/update waits (an update wait **is** a signal wait; resolved and timed-out waits are history behind the existing handles) — or `null` meaning **never started** (no header and no child rows; a headerless run whose child rows exist answers a snapshot with a `null` header). Deliberately read-only: a query never touches the workflow header — a touch would reset the retention clock (D20 cost (b)) — and is never fence-checked; a prune committing mid-snapshot surfaces as a partial view or `null` on the next call. The typed half is `Suspendo.readStepResult<T>(journal, workflowId, stepName, codec)` (reified, plus the explicit-`KSerializer` overload) — the `pollEvent` shape applied to a completed step record: one primary-key `Journal.lookup` (no optional capability needed), decoded under the D23 codec rules (`null` until the step completes; a `null` payload decoding only into a nullable type; drift surfacing as `PayloadDecodeException`). Storage: a new optional `RunQuery` interface in the read-capability posture of `RunListing`/`StepStatusCounts`, implemented by `PostgresJournal`, `SqliteJournal`, and the testkit `InMemoryJournal` — primary-key-prefix reads over the existing tables, **no migration** (a run cannot hold more rows than the distinct names its body declared, so the listing is bounded by construction). No workflow-side use: a `queryRun`/`readStepResult` call inside a workflow body stays replay-nondeterministic and excluded (D18/D21). Ktor/Spring exposure of the snapshot is slice 2, not in this change.
- **Update-with-start: `Suspendo.sendUpdateWithStart`** (design notes, D24 part 2; issue [#279](https://github.com/suspendo-dev/suspendo/issues/279)) — the update entry that can also *reach* a run that has not started, mirroring Temporal's Update-with-Start: the same parameter list as `sendUpdate` plus the workflow **body** carried at the call site (there is no registry — D1), answering a new sealed `SendUpdateWithStartResult` — deliberately not a widening of `SendUpdateResult`, so no existing exhaustive `when` recompiles. No header → `Started`: one transaction claims the `RUNNING` header by insert (`ON CONFLICT DO NOTHING`, the D16 exactly-once pattern) and inserts the `PENDING` update row, then the caller's process runs the carried body as the run's first worker — its first `awaitUpdate` consumes the just-inserted row synchronously in-process; a body that reaches an unresolved wait yields as always, leaving nothing parked in the caller's process. Header `RUNNING` → `Buffered`: byte-for-byte D19 `sendUpdate` semantics — a racing second start reduces to this arm, so two racing starts cannot double-run the body. Header terminal (`COMPLETED`/`FAILED`) → `WorkflowAlreadyTerminal`: the D17 rejection verbatim — reopening a finished run stays `AdminWriteOps.retry`. The D19 `idempotencyKey` dedup spans the new entry (a retried start returns `Duplicate` onto the original update — a crash cannot double-start), and the prune boundary is the transaction order itself: a claimed `RUNNING` header is prune-invisible (D20's terminal-only selection), while a rejection observed a tick before a prune committed is followed by a clean start on retry. Implemented on `PostgresJournal`, `SqliteJournal`, and the testkit `InMemoryJournal`, pinned by the shared `AbstractUpdateWithStartContract` (start with in-process consumption, buffered, reject, duplicate, both race shapes, and the prune boundary on real Postgres).
- **Run-snapshot admin route** (design notes, D24; issue [#278](https://github.com/suspendo-dev/suspendo/issues/278)) — `GET {basePath}/runs/{workflowId}/snapshot` under the Ktor `admin { ... }` block, beside the existing run routes: the journal's per-run `RunSnapshot` (`Suspendo.queryRun`'s answer) rendered like the other admin listings — the header (`status`, `updatedAt`, `fence`), the payload-less step rows, the pending timers with their `dueAt`, and the open waits with their signal name and pinned deadline, enums as names and instants as ISO-8601 strings. `404` when the id was never started (no header and no child rows), `501` when the bound journal lacks the `RunQuery` capability; the listing is bounded by construction, so it renders whole, and the read never touches the header, so dashboard polls cannot reset the retention clock (D20 cost (b)). The existing routes' `RunSummaryDto` wire contract is untouched.
- **Known-failed outcome predicate for side effects: `isOutcomeKnownFailed`** (design notes, D12 deferred follow-up; issue [#290](https://github.com/suspendo-dev/suspendo/issues/290)) — the knob that lets the caller declare which body failures have a definitively known remote outcome: when the side-effect block throws and the predicate matches under the default `FAIL_WITH_MANUAL_RESOLUTION`, the engine commits `FAILED` via `SideEffectJournal.failSideEffect` (guarded, D20) and throws `SideEffectFailedException` instead of escalating to manual resolution, so replays keep failing terminal with the same exception rather than waiting for an operator. Consulted only for a deterministic body failure — never an engine timeout (the remote outcome is unknown by definition), never a cancellation (D9), not on replay of an `INTENT_RECORDED` row (nothing in-process to classify), and entirely out of scope under `IDEMPOTENT_RETRY`. Defaults to `{ false }`: without a predicate, every failure escalates exactly as before.

## 0.11.0 (2026-12-17)

### Changed

### Fixed

## 0.11.0 (2026-12-17)

The M16 release — the workflow-versioning guardrails (D10 v2). The headline:
**the engine now fingerprints what every step decodes, and replay checks the
fingerprint before it decodes** — every step completion records a per-step
schema hash, default-on and computed over the **decoded shape** so a
D13-wrapped payload hashes identically to an unwrapped one
([#267](https://github.com/suspendo-dev/suspendo/issues/267)), and the
replay-time compatibility check compares the journaled hash with the
current code's hash **before any decode** under `SchemaMismatchPolicy` —
`WARN_AND_CONTINUE` (default: one structured warning, then decode as
normal), `FAIL_FAST` (the typed `StepSchemaMismatchException`), or
`IGNORE` ([#268](https://github.com/suspendo-dev/suspendo/issues/268)) —
with the `version: Int = 1` bump knob on the typed `step<T>` overloads and
the `suspendo.step.schema.mismatch` Micrometer counter plus the
`schemaMismatchPolicy` plumbing in the Ktor and Spring hosts
([#269](https://github.com/suspendo-dev/suspendo/issues/269)).
**Upgrade note:** Postgres users apply `V12__add_step_schema_hash.sql`
(additive and rerunnable, like V6/V7/V10/V11) when upgrading past 0.10.x —
Postgres is still never auto-migrated; SQLite upgrades in place; pre-V12
rows stay NULL and never mismatch. **No source break, no behavior change
by default:** the raw `step` signature is untouched, `WARN_AND_CONTINUE`
changes no outcome, and every existing call shape and implementor compiles
unchanged.

### Added

- **`suspendo.step.schema.mismatch` Micrometer counter and the Ktor/Spring `schemaMismatchPolicy` plumbing** (design notes, D10 v2; issue [#269](https://github.com/suspendo-dev/suspendo/issues/269)) — the ops surface for the replay compatibility check. `SuspendoSchemaMismatchMetrics` (suspendo-micrometer) binds the counter and is fed through `Suspendo.workflow`'s `onSchemaMismatch` hook — bind the binder, pass `mismatchMetrics::onSchemaMismatch` at the host's workflow call sites (the same host-fed posture as `SuspendoRetentionMetrics.incrementPruned`; optional extra tags, and incrementing before `bindTo` fails fast so no count is dropped silently). Only `WARN_AND_CONTINUE` events increment — under `FAIL_FAST` the typed `StepSchemaMismatchException` is the signal and `IGNORE` is the operator's requested silence; the hook still fires under every policy and the `SchemaMismatchEvent` carries the observed `policy` for hosts that want their own filter. The knob is exposed in the hosts' existing config shapes: the Ktor plugin gains `workflow { schemaMismatchPolicy = ...; onSchemaMismatch = ... }`, read back through the `SuspendoWorkflowKey` application attribute (the plugin runs no workflow invocations of its own — the host threads the values into its own `Suspendo.workflow` call sites); plain Spring gains `suspendo.schema-mismatch-policy` on `SuspendoSettings` (`@Value`, the `drain-timeout-millis` pattern; the value is the enum name); Boot gains the same property on `SuspendoProperties` (relaxed binding), passed through the autoconfigured settings bean.
- **Replay-time schema compatibility check under `SchemaMismatchPolicy`** (design notes, D10 v2; issue [#268](https://github.com/suspendo-dev/suspendo/issues/268)) — the check half of the workflow-versioning guardrails: on every `COMPLETED` step lookup, before any decode, the engine compares the journaled `schema_hash` (issue [#267](https://github.com/suspendo-dev/suspendo/issues/267)) with the hash the current code computes — both non-null; NULL on either side never mismatches (pre-guardrail rows, D13-legacy rows, testkit doubles). `Suspendo.workflow(...)` gains two knobs with production defaults: `schemaMismatchPolicy` — `WARN_AND_CONTINUE` (default: one structured warning through the engine's `System.Logger`, then decode as normal), `FAIL_FAST` (a typed `StepSchemaMismatchException` carrying `workflowId`, `stepName`, both hashes, and the version, thrown before the codec runs), and `IGNORE` (silent escape hatch for reviewed additive migrations) — and `onSchemaMismatch`, the counter wiring hook that fires once per detected mismatch before the policy reacts, exposing a `SchemaMismatchEvent` for the `suspendo.step.schema.mismatch` Micrometer counter (bound by suspendo-micrometer in a follow-up; the engine carries no metrics dependency). Workers replaying through `Suspendo.workflow` inherit the policy they were wired with.
- **Per-step schema hash recorded on every step completion** (design notes, D10 v2; issue [#267](https://github.com/suspendo-dev/suspendo/issues/267)) — the recording half of the workflow-versioning guardrails, default-on for new runs: `StepOutcome.Completed` carries a nullable `schemaHash` — SHA-256 over `(stepName, version, canonicalSerialDescriptorTree)` for typed steps (the compile-time-generated `SerialDescriptor`, zero reflection) and `(stepName, version, "raw")` for untyped raw steps — computed in the shared completion path and hashed from the **decoded shape**, never the stored bytes, so a D13-wrapped payload hashes identically to an unwrapped one. The typed `step<T>` overloads (reified and explicit-serializer) gain `version: Int = 1` (the intentional-bump knob; the raw overload keeps its exact signature and always records version 1); storage: Postgres migration `V12__add_step_schema_hash.sql` (nullable `schema_hash` column, additive and rerunnable — Postgres is still never auto-migrated), SQLite in-place idempotent provisioning, and the testkit's `InMemoryJournal` round trip. Pre-guardrail rows keep NULL. The replay-time compatibility check that consumes this hash is D10 v2 slice 2 (not in this change).

### Changed

### Fixed

## 0.10.0 (2026-12-15)

The M15 release — the public-API consistency sweep (D23). The headline:
**the public API now speaks one Duration type and typed steps** — every
`java.time.Duration` parameter across the nine published modules gained an
additive `kotlin.time.Duration` twin (public functions, default-bodied
capability members, secondary constructors —
[#252](https://github.com/suspendo-dev/suspendo/issues/252)/[#253](https://github.com/suspendo-dev/suspendo/issues/253)),
and `WorkflowContext.step<T>()` (the reified and explicit-serializer
overloads) journals typed results through the unchanged D7 codec and step
engine ([#254](https://github.com/suspendo-dev/suspendo/issues/254)) —
`step<Order>("fetch") { repo.load(orderId) }` now compiles, exactly as the
README pitch always sketched. **One stated 0.x behavior change:**
`SuspendoMetrics.journalStatusCounts` and `SuspendoMetrics.unknownSideEffects`
throw `UnsupportedOperationException` (not `IllegalArgumentException`) when
the journal lacks the capability, matching the engine-wide posture and the
queue/retention binders
([#255](https://github.com/suspendo-dev/suspendo/issues/255)). **No source
break, no migration:** every existing `java.time.Duration` call shape and
every custom `Journal`/`QueueJournal` implementor compiles and binds
unchanged; no schema change (still V1–V11).

### Added

- **`kotlin.time.Duration` twins for the public functions and capability members that take `java.time.Duration`** (design notes, D23; issue [#252](https://github.com/suspendo-dev/suspendo/issues/252)) — `WorkflowContext.delayUntil`, `Suspendo.enqueueAndAwait` / `enqueueAndAwaitOrNull` (reified and explicit-serializer), `UpdateHandle.reply`, `Suspendo.prune` / `countPrunable`, and the default-bodied `QueueJournal.retryItem` / `parkItem` and `RetentionOps.prune` / `countPrunable`: each converts and delegates to its `java.time` original, `enqueueAndAwait`'s `pollInterval` is required on the twin so calls that omit it stay unambiguous, and `Duration.INFINITE` (or its negation) fails fast with `IllegalArgumentException`. Every existing `java.time` call shape and every existing implementor is unchanged.
- **`kotlin.time.Duration` secondary constructors and `QueueJournal.claimNextItem` twin in `suspendo-core`** (design notes, D23; issue [#253](https://github.com/suspendo-dev/suspendo/issues/253)) — additive `kotlin.time.Duration` secondary constructors on `QueueSpec` (class and reified factory), `QueuePoller`, `SchedulePoller`, `SignalPoller`, `TimerPoller`, `BackfillBounds`, and `MissedRunPolicy.FireOnceLatest`, plus a default-bodied `QueueJournal.claimNextItem` twin: each enforces finite durations (failing fast with `IllegalArgumentException` on `Duration.INFINITE` / `-Duration.INFINITE`) and delegates to its `java.time` original, keeping every existing `java.time` call shape unambiguous.
- **Typed `WorkflowContext.step<T>()` overloads over `StepCodec`** — additive reified `step<T>(name, timeout, retry, codec, block)` and explicit-serializer `step(name, serializer, timeout, retry, codec, block)` members delegating through the unchanged step engine, replay guard, run fence, and D7 null-payload decode rule (`T?` decodes `null` cleanly; non-nullable `T` throws `PayloadDecodeException`); raw `step(name, timeout, retry) { String? }` stays unchanged and all existing raw call shapes keep binding to it (design notes, D23; [#254](https://github.com/suspendo-dev/suspendo/issues/254)).
- **`kotlin.time.Duration` twins for `suspendo-spring`, `suspendo-micrometer`, and `suspendo-test`** (design notes, D23; issue [#253](https://github.com/suspendo-dev/suspendo/issues/253)) — secondary constructors on `SuspendoRetentionPruner` and `SuspendoRetentionMetrics`, plus `SuspendoMetrics.retentionMetrics` and `VirtualClock.advanceBy` overloads: each enforces finite durations (failing fast with `IllegalArgumentException` on `Duration.INFINITE` / `-Duration.INFINITE`) and delegates to its `java.time` original, keeping every existing `java.time` call shape unchanged.

### Changed

- **Source break (behavioral, stated): the journal-status and unknown-side-effect Micrometer binders now throw `UnsupportedOperationException`, not `IllegalArgumentException`, when the journal lacks the capability** — `SuspendoMetrics.journalStatusCounts` / `SuspendoJournalMetrics` (missing `StepStatusCounts`) and `SuspendoMetrics.unknownSideEffects` / `SuspendoSideEffectMetrics` (missing `SideEffectResolutionOps`) align with `SuspendoQueueMetrics` and `SuspendoRetentionMetrics`: a journal without the optional capability is an unsupported operation on that backend, not a bad argument. Catch sites around these binders must catch `UnsupportedOperationException`; the fail-fast-at-binding timing, the message, and the nothing-registered guarantee are unchanged ([#255](https://github.com/suspendo-dev/suspendo/issues/255)).

### Fixed

## 0.9.0 (2026-12-13)

The M14 release — queue lifecycle & durable-wait ergonomics, and the
stale-writer fencing that stands under every admin verdict. The headline:
**a queue run's life is now a first-class lifecycle** — every finished queue
run finalizes its run header at the poller's invocation boundary, so a
handler-less or stepped queue run is retention-prunable like any other run
([#216](https://github.com/suspendo-dev/suspendo/issues/216)); a handler that
ends in a durable wait parks its item with
`QueueJournal.parkItem(itemId, retryDelay)` on the separate
`QueueSpec.yieldRetryDelay` cadence instead of holding its `maxConcurrency`
slot, so durable waits no longer starve a queue
([#216](https://github.com/suspendo-dev/suspendo/issues/216)); a run killed
while its item is parked has that item dead-lettered, not left to replay as a
zombie park loop ([#245](https://github.com/suspendo-dev/suspendo/issues/245));
and a killed run's item is unclaimable by a fresh invocation once its lease
expires — the fresh-path adoption arm carries the same terminal-header
anti-join the stepped claim has had since
[#60](https://github.com/suspendo-dev/suspendo/issues/60)/[#176](https://github.com/suspendo-dev/suspendo/issues/176)
([#242](https://github.com/suspendo-dev/suspendo/issues/242)). The admin
verdict stands under it all: every admin write bumps a monotone fence on the
run header (Postgres migration `V11__run_fence.sql`, SQLite provisions the
column in place), a stale writer's journaled step write aborts with the typed
`WorkflowFenceChangedException` before it lands, and the queue poller's
boundary verdicts are fence-checked the same way
([#223](https://github.com/suspendo-dev/suspendo/issues/223)). Six medium
audit fixes ride along — terminal queue verdicts stay terminal, a schedule
tick's success verdict no longer masquerades as a failure, SQLite's in-place
queue rebuild is one transaction, an inner `withTimeout` is the body's
failure, `enqueueAndAwait` validates before enqueueing, and the mutating
V6/V7/V10/V11 migrations are rerunnable
([#243](https://github.com/suspendo-dev/suspendo/issues/243)). **Source
break:** `Journal.touchWorkflowHeader` returns a `WorkflowHeaderTouch?` (the
fence handle) instead of `Boolean` — custom `Journal` implementors and direct
callers must adapt
([#223](https://github.com/suspendo-dev/suspendo/issues/223)).

### Added

- **`QueueJournal.parkItem(itemId, retryDelay)`** — the yield-park twin of `retryItem` with the failure counting removed: a RUNNING item returns to `PENDING` with its attempt budget untouched, its concurrency slot released, and a backend-clock re-claim gate; implemented on every backend and pinned by the queue contracts ([#216](https://github.com/suspendo-dev/suspendo/issues/216)).
- **`QueueSpec.yieldRetryDelay`** (default 1 s, `DEFAULT_YIELD_RETRY_DELAY`) — the documented re-claim cadence for a parked item, deliberately separate from `retryDelay`: a failure-retry backoff and a durable-wait replay cadence are unrelated knobs and must not conflate. Strictly positive — a zero cadence would re-claim the parked item forever inside one scan ([#216](https://github.com/suspendo-dev/suspendo/issues/216)).
- **`queueItemIdFromWorkflowId(workflowId)`** — best-effort inverse of `queueWorkflowId`: parses the originating item id out of the documented `queue:<name>:<itemId>` format (from the end — queue names may contain colons); `null` for non-queue ids ([#216](https://github.com/suspendo-dev/suspendo/issues/216)).

### Changed

- **Queue runs now finalize their run header at the poller's invocation boundary, and a yielded item parks instead of holding its slot** — two halves of one terminal-contract gap (D18, [#216](https://github.com/suspendo-dev/suspendo/issues/216)). `QueuePoller.executeClaimed` now writes the run-header verdict after the item verdict: COMPLETED on handler success, FAILED on every failure-policy branch, **never** on a yield (a parked run is not terminal), with `markWorkflowCompleted`/`markWorkflowFailed` promoted from the concrete backends to the `QueueJournal` capability as unconditional upserts — so a queue run whose handler used no steps (which previously created no header at all) gets one too, and every finished queue run becomes retention-prunable: before this change, a stepped queue run's step journal, timers, signals, and events accumulated outside the D20 pruner forever, because the header stayed RUNNING. A handler that ends in a durable wait (`delayUntil`, `awaitSignal`) parks its item PENDING via `parkItem` — no attempt increment, no `maxFailures` consultation, no new status — releasing its `maxConcurrency` slot immediately: with `maxConcurrency = 1` and several durable waits open, a queue no longer starves in lease-expiry re-execution cycles. The parked item re-claims on `yieldRetryDelay` and each replay skips its journaled steps; the replay that finally runs past the wait completes item and header together. This is an ergonomics + correctness-of-long-running-queues fix, not a data-loss bug: both facets had workarounds today (handlers calling `finalizeRun` themselves; handlers avoiding durable waits). Admin `retry` now derives the originating queue item from the documented workflow-id format and requeues it PENDING in the same transaction (best-effort, NOT_FOUND-tolerant), so the reopened steps actually get a worker again — including for step-less queue runs, whose header-only existence now counts as an addressable run; `kill` deliberately does not requeue. No migration: a journal holding RUNNING headers of past queue runs and RUNNING yielded items is healed on first touch — a successful replay finalizes them, a yielded item re-enters the park cadence ([#216](https://github.com/suspendo-dev/suspendo/issues/216)).

### Fixed

- **A run killed while its item is parked can no longer replay as a zombie park loop — the kill dead-letters the parked item** (issue [#245](https://github.com/suspendo-dev/suspendo/issues/245), the D18 seventh follow-up). `kill` left a parked item `PENDING`: the [#242](https://github.com/suspendo-dev/suspendo/issues/242) anti-join fences only the expired-lease adoption arm (a `RUNNING` item), and the next-pending arm is deliberately unguarded (a `PENDING` item under a `FAILED` header is the capped-retry state), so a killed run's parked item re-claimed the moment its park cadence expired, replayed the handler, yielded again, and re-parked — a zombie park loop on a killed run whose wait resolving would even flip the killed header `COMPLETED` at the boundary (a fresh invocation, fence-anchored at the moved fence, is permitted). The kill now derives the originating item from the documented workflow-id format (the #216 `queueItemIdFromWorkflowId` parse, reused by every backend — no per-backend parser) and — best-effort, only when the item exists and is currently `PENDING` — dead-letters it inside `runAdminWrite`'s kill transaction: one guarded `UPDATE … WHERE status = 'PENDING'` committing with the step marks and the header verdict. A `RUNNING` item is untouched (#244's closed case) and the operator's `deadLetterItem` capability is unchanged. No schema change, no new status, no fence change; both claim arms keep their #244 shapes. `retry` stays the undo: its `FAILED`/`DEAD` requeue arm re-admits the dead item and the replay completes item and header together. SQLite and the testkit journal carry no admin surface (the documented posture), so their shared-contract kill/retry seams gain the same derivation — the kill-then-claim refusal and the kill-then-retry composition are pinned on Postgres (real kill/retry), SQLite, and the testkit journal, and the pinned #122 capped-retry case and the failure-policy suite stay green untouched (a `PENDING` item under a `FAILED` header remains claimable, because the kill's verdict only ever moves a parked item).
- **A killed queue run's item is no longer re-claimable by a fresh invocation once its lease expires** (issue [#242](https://github.com/suspendo-dev/suspendo/issues/242), the D18 sixth follow-up). `kill` finalizes the run header FAILED but never touches the item row, so a killed queue run's item stayed RUNNING with an expiring lease — and the queue claim's expired-lease adoption arm had no header check, so a fresh invocation adopted the item, re-executed the handler, and its boundary verdict (which a fresh invocation's fence anchor permits) flipped the killed header COMPLETED: the operator's kill was undone without any stale writer involved. The adoption arm now carries the same `NOT EXISTS` terminal-header anti-join the stepped claim has had since [#60](https://github.com/suspendo-dev/suspendo/issues/60)/[#176](https://github.com/suspendo-dev/suspendo/issues/176), on Postgres and SQLite and pinned by the shared queue lifecycle contract on the testkit journal too: a killed run's item stays unclaimable until `AdminWriteOps.retry` reopens the header (kill → item unclaimable → retry → item re-claimed → replay completes is verified end to end on every backend). The claim's **next-pending** arm stays deliberately unguarded — a PENDING item under a FAILED header is the failure policy's capped-retry state (item requeued PENDING, header FAILED at the #216 boundary) and the operator requeue's state (a run killed after dead-lettering resumes on requeue), both legitimate claims — so `requeueItem` and the failure policy behave exactly as before, and the #122/#216 docs sentence ("the queue claim path never consults the run-header") is corrected to scope it to the next-pending arm. Headerless items (no run-header row) stay claimable — the pre-#60 first-run semantics, unchanged. Index health pinned EXPLAIN-side on both SQL backends: the adoption arm stays on `suspendo_queue_items_running` with the anti-join as one header-PK probe per candidate, the next-pending arm stays on `suspendo_queue_items_pending`.
- **A stale queue verdict can no longer overwrite a terminal verdict** — `QueueJournal.completeItem`/`failItem` (the consumer's COMPLETED/FAILED write) accepted any transition: a consumer finishing after an admin dead-lettered its RUNNING item flipped DEAD back to COMPLETED, and a stale `failItem` re-failed an already-COMPLETED item. Both stores' verdict UPDATE is now guarded `status IN ('PENDING', 'RUNNING')` — the exact guard the dead-letter, retry, park, and requeue writes already carried — so a terminal item stays terminal under any late verdict; a no-op, not an error, matching `retryItem`'s documented no-op contract. Pinned on the shared queue controls contract across the Postgres, SQLite, and testkit journals ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 1).
- **A schedule tick whose handler succeeded but whose success-verdict write failed no longer surfaces as a failed tick** — `SchedulePoller.runTickBody` caught the verdict write inside the handler's failure branch, so a transient journal blip on `finishScheduledRun(completed = true)` was reclassified as a handler failure and flipped the successful tick with a `completed = false` write. The success verdict now runs outside the catch: a verdict-write failure surfaces as itself (the scan-loop rule keeps the poller alive), and the FAILED verdict is reserved for handler failures. Pinned by a failing-first spec on the guarded finalization ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 2).
- **SQLite's in-place queue rebuild is one transaction** — the pre-failure-policy upgrade (rename the legacy `suspendo_queue_items`, rebuild at the final shape, copy, drop) committed statement by statement on an autocommit connection, so a crash after the rename left no queue table at all: the next open's `CREATE ... IF NOT EXISTS` silently provisioned a fresh empty one and every legacy row stayed stranded in the renamed table forever. The four statements now run as one transaction (SQLite's DDL is transactional), so a crash mid-provision rolls the whole rebuild back and the next open re-runs it from the intact legacy shape. Pinned by a failing-first spec that crashes the rebuild between its statements on a file-backed database ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 3).
- **An inner `withTimeout` inside a step or side-effect body is a body failure, not the engine's timeout** — the classifier matched any `TimeoutCancellationException` thrown while the coroutine was active, so a body running under an inner `withTimeout` was journaled as `StepTimedOutException` with the ENGINE's window ("timed out after 10s" for a 5 ms inner timeout; "timed out after Infinity" with no engine timeout at all) and escalated side-effect intents to manual resolution for a timeout the engine never measured. The attempt outcome now records whose timeout fired, decided by the exception's arrival path (the engine's TCE crosses the `withTimeout` boundary; an inner one arrives block-captured): the engine's stays a `StepTimedOutException`, an inner one is journaled with its own message under the step's own retry policy and rethrown unchanged. External cancellation (including an outer `withTimeout` around the whole workflow) still propagates without journaling ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 4).
- **`enqueueAndAwait`/`enqueueAndAwaitOrNull` validate before enqueueing** — the await knobs (`resultStepName` blank, `pollInterval` non-positive, `timeout` negative) were validated inside the shared poll loop, after the enqueue argument had already been evaluated: an invalid call persisted a PENDING item it then abandoned with an `IllegalArgumentException`. Both entry points now fail fast before the enqueue side effect; nothing is persisted. Pinned by a failing-first spec asserting the journal stays empty after each invalid call ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 5).
- **The mutating Postgres migrations are rerunnable** — the module never auto-migrates, and V6/V7/V10 carried bare `ALTER TABLE ... ADD COLUMN` (V6 also a bare `DROP CONSTRAINT`), so an operator replaying the chain against a schema that already carried the change hit `column "attempts" already exists`-style errors where V1-V5 replay cleanly (`IF NOT EXISTS` everywhere). V6/V7/V10 now guard their statements (`ADD COLUMN IF NOT EXISTS`, `DROP CONSTRAINT IF EXISTS`), so a replayed partial chain converges to the same schema — V11 joins the convention (#225 follow-up: the same bare `ADD COLUMN` in the run-fence migration). Pinned by a spec applying V6, V7, and V10 twice — and V11 twice — against a real Postgres schema ([#243](https://github.com/suspendo-dev/suspendo/issues/243), audit finding 8).
- **A stale writer can no longer resurrect a killed run — the admin verdict stands** (issue [#223](https://github.com/suspendo-dev/suspendo/issues/223), D20 amendment). `AdminWriteOps.kill` can only run against a quiescent run, but an invocation whose lease expired mid-flight (GC pause, network partition) still holds a live write path into the killed journal: its next `complete` superseded the kill's step marks (`COMPLETE_STEP`'s `WHERE status <> 'COMPLETED'` lets a completion supersede FAILED) and its next `markRunning` flipped the killed run's FAILED header back to RUNNING, re-adopting a run the operator explicitly killed. Every admin write now bumps a monotone fence counter on the run header — `suspendo_workflows.fence` (Postgres migration `V11__run_fence.sql`, additive `ADD COLUMN ... DEFAULT 0`, apply after V10; SQLite provisions the column in place at open, the same upgrade mechanism that added the D22 queue-controls columns; the testkit in-memory journal carries the same field) — **both `kill` and `retry` bump** (a pre-retry stale writer must not write into a freshly reopened run either). The engine's guarded access records the header's fence at an invocation's first touch (`Journal.touchWorkflowHeader` now returns a `WorkflowHeaderTouch` carrying the fence — the touch is the fence handle, `null` is still the no-header verdict), and every journaled step write (`markRunning`, `complete`, `fail`) re-touches and compares: a mismatch aborts the invocation with the typed `WorkflowFenceChangedException` ("the admin verdict stands; re-adopt or retry the run") before the write lands — one fence check at the guard, no per-statement SQL changes. The queue poller's boundary header verdicts (`markWorkflowCompleted`/`markWorkflowFailed`, issue #216) and the host's `finalizeRun` verdict are the run-level analogue and are fence-checked the same way: a kill that commits under an execution skips the boundary write, so a killed run is never overwritten by the stale completion of the handler it killed (the item verdict always commits — the fence arbitrates the run header only). Reads are never fence-checked: a stale read cannot resurrect anything. `retry` after a kill works — a fresh adoption anchors at the moved fence and runs; the pre-kill invocation stays fenced off even after the retry. Upgrade story: existing rows take fence 0 — runs killed before the upgrade stay dead through the existing claim-scan arm that refuses `"killed by admin"` steps, and fencing begins at the first admin write after the upgrade. Deterministic race coverage (parked-invocation handshakes, no sleeps): the shared run-fence contract pins the stale-abort, fresh-anchor, kill-then-reopen, and fenced-boundary cases on Postgres (real kill/retry plus storage-level probes), SQLite, and the testkit journal, and the engine-level fence matrix lives in `GuardedReplayStartSpec`. Step-write touch cost changes by design: a run now pays one fence touch per journaled step write (reads pay exactly what D20 charged before).

## 0.8.1 (2026-12-06)

The correctness release — one day, ten verified journal/lifecycle defects fixed
through the PR gate, each with a failing-first regression test on every backend
it touches. The headline: **a step's recorded result is now inviolable** — no
payload can fail its completion write ([#173](https://github.com/suspendo-dev/suspendo/issues/173),
[#191](https://github.com/suspendo-dev/suspendo/issues/191) — every `PostgresJournal`
payload column round-trips any `String?`), no stale worker's late failure can
erase a completed step ([#177](https://github.com/suspendo-dev/suspendo/issues/177)),
and no poll loop, backfill window, heartbeat, or adoption classification can
lose or misreport work that already happened ([#174](https://github.com/suspendo-dev/suspendo/issues/174),
[#178](https://github.com/suspendo-dev/suspendo/issues/178),
[#179](https://github.com/suspendo-dev/suspendo/issues/179),
[#180](https://github.com/suspendo-dev/suspendo/issues/180)). SQLite gets the
two engine-parity fixes its Postgres twin already had — real lease expiries
([#175](https://github.com/suspendo-dev/suspendo/issues/175)) and the
terminal-run claim guard ([#176](https://github.com/suspendo-dev/suspendo/issues/176)) —
and the shipped docs stop promising an adoption loop the hosts never ran
([#181](https://github.com/suspendo-dev/suspendo/issues/181)). Two post-0.8.0
fixes ride along: `Suspendo.VERSION` is generated from the build instead of
lying since 0.1.0 ([#209](https://github.com/suspendo-dev/suspendo/issues/209) —
this release is the first whose constant reads `0.8.1`), and a subclassed
`PostgresJournal` is honoured by `PostgresWorker` instead of silently rebuilt
([#205](https://github.com/suspendo-dev/suspendo/issues/205)). The retention
metrics report the events table ([#222](https://github.com/suspendo-dev/suspendo/issues/222)).

### Added

### Changed

- **KDoc and the docs site tell the truth about `workers`** — the hosts (Ktor plugin, Spring lifecycle, Boot starter) start no adoption loop: the `workers` coroutines poll a stub that always reports "no work", so installing the plugin or starter never pulls from the journal and never adopts an orphaned run. The shipped text now says so, points hosts that want crash recovery at `PostgresWorker` (as the examples already run it), and states that `workers` today sizes only the placeholder coroutines and the shutdown drain ([#181](https://github.com/suspendo-dev/suspendo/issues/181)).

### Fixed

- **`suspendo.retention.pruned` finally reports the events table** — `PruneResult.eventsDeleted` (D21) never reached the metrics: the `tableCounts` map behind the per-table `suspendo.retention.pruned{table=…}` counter series listed `runs, steps, timers, signals, signal_waits, side_effects, queue_items` and omitted `events`, so every prune of an events-era journal deleted event rows the operator could not see; `"events"` now joins the map as its last entry (the D20 table order — events joined the prune last), its series is created at bind time like the other seven, and the retention specs pin the eight-series domain plus a known-count increment ([#222](https://github.com/suspendo-dev/suspendo/issues/222)).
- **`Suspendo.VERSION` no longer lies about the library version** — the constant was hard-coded `"0.0.1-SNAPSHOT"` while every release bumped only the build file, so the published constant (and anything reading it) reported a version from before the first release: the root build now writes the project version into a `dev/suspendo/version.properties` resource packed into every published module's jar (`writeVersionProperties` task in the shared publishing block), and `Suspendo.VERSION` reads it from the classpath at first access — the public name and type (`public val VERSION: String`) are unchanged, a missing or unreadable resource falls back to `"unknown"` and never throws, and releases bump only `version =` in the root build file from now on ([#209](https://github.com/suspendo-dev/suspendo/issues/209)).
- **`PostgresWorker` no longer silently rebuilds a subclassed `PostgresJournal` into a plain one** — since [#200](https://github.com/suspendo-dev/suspendo/issues/200) opened the class (`open` journal, `open renewWorkflowLease` — the heartbeat spec's own failure-injection seam), a consumer's subclass was honoured everywhere except inside the worker: when the journal's `leaseDuration` differed from [LeasePolicy.leaseDuration], the worker constructed a plain `PostgresJournal` for every execution — claim, heartbeat renewal, replay — and the overrides never ran; the journal you pass is now the journal that executes: a subclass with a conflicting policy duration fails fast at worker construction with `IllegalArgumentException` (pass the policy's duration to the journal or drop the subclass), a subclass with a matching duration is executed as-is as it already was, and a plain (non-subclass) journal keeps the exact prior rebuild — no behaviour change for existing non-subclass users ([#205](https://github.com/suspendo-dev/suspendo/issues/205)).
- **`PostgresWorker` no longer reports a yielded run as an error** — an adopted replay that ends in a durable wait (`delayUntil` or `awaitSignal`, including inside a step) unwinds with `WorkflowYieldedException`: that is a sleeping run, not a failed one, but the adoption loop passed it to `onError` and took the `adoptionInterval` idle pause (a wait inside a step repeated the error report on every lease expiry), and `adoptOnce` threw it at the caller — the replay outcome is now classified the way `QueuePoller` and `SchedulePoller` already classify it at their invocation boundaries: no error surfaced, no idle pause, `adoptOnce` returns the claim, and every other failure keeps its exact prior behavior ([#180](https://github.com/suspendo-dev/suspendo/issues/180)).
- **One failed `PostgresWorker` lease renewal no longer aborts a healthy in-flight run** — the adoption heartbeat (`renewWorkflowLease` every [LeasePolicy.heartbeatInterval]) had no catch, so one transient renewal failure (pool timeout, deadlock, a database blip) failed the heartbeat child, cancelled the run's scope, and abandoned a body that was executing fine — the step stayed RUNNING and was re-executed after lease expiry, repeating its effects although nothing was wrong with the run: a failed renewal is now reported through the worker's `onError(workflowId, cause)` callback and the heartbeat keeps ticking (the next tick may succeed); if renewals keep failing until the lease expires, another worker adopts the run — the documented at-least-once contract. `CancellationException` still stops the heartbeat immediately, and `adoptOnce` keeps the run alive the same way (it has no callback to report to) ([#179](https://github.com/suspendo-dev/suspendo/issues/179)).
- **`fail` no longer overwrites a COMPLETED step on any journal** — the `FAIL_STEP` upserts on Postgres and SQLite now carry the same `status <> 'COMPLETED'` guard `COMPLETE_STEP` and `MARK_RUNNING` already had, and both in-memory journals keep a recorded `StepOutcome.Completed`: a late failure from a stale worker (its lease expired while it was still running and another worker completed the step) can no longer erase the recorded result and force the next adoption to re-execute the step — the winner's verdict stands ([#177](https://github.com/suspendo-dev/suspendo/issues/177)).
- **Every `PostgresJournal` payload column round-trips any `String?`** — #173 fixed the step-completion write; the same class-22 failure (a payload that is not valid JSON, or contains U+0000) still hit the other seven user-payload writes: `sendSignal`, `sendUpdate`, the wait claim's `resolved_payload` copy, `recordUpdateReply`, `publishEventRecord`, `enqueue`, and `completeSideEffect`/`resolveCompleted`. All eight payload statements now run in one payload-retry transaction: the direct `jsonb` cast first, and on a Postgres data exception the already-rolled-back transaction reruns once with the lossless wrapper — `{"dev.suspendo.raw.v1":"<base64 of the payload's UTF-8 bytes>"}` — unwrapped on every read; payloads Postgres accepts stay stored exactly as before. The JDBC savepoint #189 took on every step completion is gone (the retry is transaction-level, no extra statement on the common path) ([#191](https://github.com/suspendo-dev/suspendo/issues/191), D13 amendment).
- **`SchedulePoller.backfill` no longer loses the ticks after a failing one** — `backfillSchedule` commits a RUNNING header for every tick in the window up front, but the execution loop aborted on the first failing tick, so the remaining claimed ticks never executed and could not be reclaimed later (`claimDueSchedule` never fires past ticks and a repeated backfill dedups on the header); every claimed tick now executes, non-cancellation failures are collected across the whole window, and once all ticks have run the first failure is rethrown with the later ones attached as suppressed exceptions — a `CancellationException` still aborts the remaining ticks immediately ([#178](https://github.com/suspendo-dev/suspendo/issues/178)).
- **`PostgresJournal` round-trips any `String?` step payload** — a payload Postgres rejects as `jsonb` (not valid JSON, or text containing U+0000) no longer fails the completion *after the body already ran* (the row stayed RUNNING and was re-adopted on every lease expiry, re-executing the step): the write is retried with a lossless wrapper — `{"dev.suspendo.raw.v1":"<base64 of the payload's UTF-8 bytes>"}` — and unwrapped on every read, while payloads Postgres accepts stay stored exactly as before ([#173](https://github.com/suspendo-dev/suspendo/issues/173), D13 amendment).
- **Poll loops no longer die on the first failing scan** (`suspendo-core`, hosts: `suspendo-spring`, `suspendo-ktor`) — a non-cancellation exception escaping one `pollOnce()` scan is delivered to the scope's `CoroutineExceptionHandler` and the loop keeps scanning on its interval, instead of ending that poller's job for the life of the process ([#174](https://github.com/suspendo-dev/suspendo/issues/174)). Without a handler in the scope the job fails exactly as before; `CancellationException` still cancels the loop. All four public loops (`QueuePoller`, `SchedulePoller`, `SignalPoller`, `TimerPoller`) share one isolated runner, so Spring/Boot hosts (which call `start()` directly for all four) and the Ktor plugin's timer and signal pollers (which use the public `start()`) survive a failed scan; `pollOnce`, `executeClaimed`, and the claim SQL are unchanged.
- **`markRunning` on SQLite stored the lease duration as the lease expiry** — every engine-written step lease expired at 1970-01-01, so a second `claimNext` re-executed a step that was running right now, `renewLease` refused to renew it, and the LIVE_LEASE guard in the side-effect resolution ops never fired for engine-written leases; the bind is now `now + leaseDuration`, the expiry `claimNext` has always written ([#175](https://github.com/suspendo-dev/suspendo/issues/175)).
- **`claimNext` on SQLite adopted orphaned rows of finished runs** — the claim scan (`CLAIM_CANDIDATE`) selected any non-COMPLETED row with a free or expired lease, so a RUNNING or FAILED step row whose run-header was already terminal (COMPLETED, or FAILED by a host verdict) was re-claimed on every poll and looped claim → lease expiry → re-claim forever; the scan now carries the same `NOT EXISTS` anti-join on `suspendo_workflows` the Postgres `CLAIM_NEXT` has had since [#60](https://github.com/suspendo-dev/suspendo/issues/60) — headerless legacy rows (journals predating run-headers, direct journal usage) stay claimable, and the scan keeps its `suspendo_step_journal_due` index with the anti-join as one PK probe per candidate ([#176](https://github.com/suspendo-dev/suspendo/issues/176)).

## 0.8.0 (2026-12-05)

Queue controls — the three D18 deferrals that remained: per-item **priority**
(higher wins, opt-in, byte-identical defaults), per-queue dispatch **rate
limiting** (a DB-clock trailing-window gate judged inside the per-queue
advisory lock — global across workers on one journal, restart-proof), and
**bounded-depth** enqueue rejection (atomic count-then-insert under the same
lock, typed `EnqueueResult.Refused`). One additive schema migration (V10
queue controls) ships with the journals; apply it in order before upgrading —
Postgres is never auto-migrated, SQLite upgrades in place on open.

### Added

- **Queue controls engine** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — the three D18 deferrals as opt-in knobs ([#166](https://github.com/suspendo-dev/suspendo/issues/166), [#167](https://github.com/suspendo-dev/suspendo/issues/167), D22): `priority: Int = 0` on the enqueue paths (higher wins — a deliberate departure from the competitors' low-wins convention, stated in D22; all-`0` rows keep the exact settled claim order; survives retry and requeue), `maxLaunchesPerSecond: Int?` on `QueueSpec` (a trailing-window launch count on the new `claimed_at` column, judged inside the existing per-queue advisory lock — global across workers and restart-proof; the in-memory token bucket was the explicitly rejected alternative), and `maxDepth: Long?` on the enqueue paths (atomic count-then-insert under the same lock; `EnqueueResult.Refused(queueName, maxDepth, currentDepth)` with nothing persisted). Additive `V10__queue_controls.sql` (`QUEUE_CONTROLS_DDL_RESOURCE`: the two columns + the claim-index swap to `priority DESC, updated_at ASC, item_id ASC` + a trailing-window index on `claimed_at`), SQLite upgraded in place, pinned by the new `AbstractQueueControlsContract` (ten D22-clause cases) on all three backends, including an 8-thread `maxDepth` boundary race on real Postgres (exactly 1 `Accepted`) and a V10 upgrade test on a live pre-V10 schema.
- **`QueueItemRefusedException`** (`suspendo-core`) — `Suspendo.enqueueAndAwait` / `enqueueAndAwaitOrNull` raise it when the enqueue was refused by the bounded-depth cap (`null` stays reserved for timeout; `Duplicate` still awaits the existing item).

### Changed

- **Source break (stated): `EnqueueResult` gained the `Refused` case and `itemId`/`workflowId` moved onto `Accepted`/`Duplicate`** — a refused enqueue has neither. Exhaustive `when`s over `EnqueueResult` need the new branch; direct `result.itemId` reads must move to the `Accepted`/`Duplicate` cases (KDoc states it).
- Queue claim order is now `priority DESC, updated_at ASC, fresh-before-retried, item_id ASC` — for unprioritized queues byte-identical to the settled `updated_at ASC, item_id ASC` (D22); `listQueueItems` order untouched.

## 0.7.0 (2026-12-05)

Outbound workflow events — the third member of the poll-not-yield family. A
workflow publishes typed state under a name (`publishEvent`, latest-write-wins,
journaled and replay-safe); any caller reads it with a single poll
(`Suspendo.pollEvent`, with an `after` change-detection bookmark). One additive
schema migration (V9 `suspendo_workflow_events`) ships with the journals; apply
it in order before upgrading — Postgres is never auto-migrated, SQLite upgrades
in place on open. All nine published modules unchanged from 0.6.0.

### Added

- **Outbound events engine** (`suspendo-core`, `suspendo-postgres`, `suspendo-test`) — additive opt-in `EventJournal` capability (`publishEventRecord` / `pollLatestEvent`, fail-fast posture), `WorkflowContext.publishEvent<T>(name, value, codec)` + the explicit-`KSerializer` overload admitted through the guarded replay start (D20/#140 — a pruned-mid-replay publish aborts with `WorkflowHistoryPrunedException`, never writes), `Suspendo.pollEvent<T>(journal, workflowId, eventName, codec, after): WorkflowEvent<T>?` as a plain single-read poll (`null` when never published or nothing newer than `after` — stated plainly: a poll cannot distinguish "never published" from "pruned with its run"), latest-write-wins per `(workflowId, eventName)`, no duplicate-name registry, timestamps owned by the backend clock, additive `V9__workflow_events.sql` (`EVENTS_DDL_RESOURCE`; the PK doubles as the retention-delete index), pinned by `AbstractEventJournalContract` on all backends ([#156](https://github.com/suspendo-dev/suspendo/issues/156), [#157](https://github.com/suspendo-dev/suspendo/issues/157), D21).
- **`EventJournal` on SQLite** (`suspendo-sqlite`) — the LWW upsert + `after` poll on the journal's injected `Clock`, in-place provisioning (pre-existing journal files gain the table on open), the real `eventsDeleted` in the SQLite prune, and the shared contract wired as the third backend ([#159](https://github.com/suspendo-dev/suspendo/issues/159), PR [#160](https://github.com/suspendo-dev/suspendo/pull/160)).
- **Outbound events guide** — [events.md](https://suspendo-dev.github.io/suspendo-docs/events/) on the docs site: the three outbound stories compared (`enqueueAndAwait` / `UpdateHandle.reply` / `publishEvent`+`pollEvent`), publishing and polling semantics, a progress-reporting example, migration notes, and the not-a-message-bus exclusions ([#161](https://github.com/suspendo-dev/suspendo/issues/161)).

### Changed

- **Events are run history** — D20's children list gains `suspendo_workflow_events`: a pruned run's events go with it (`PruneResult.eventsDeleted`), and a poll of a pruned run's event name returns `null` (stated consequence: no typed prune exception here — a poll carries no prior proof of existence, unlike `enqueueAndAwait`/`UpdateHandle.reply`).

## 0.6.0 (2026-12-05)

Journal retention — closing the last "the library never deletes anything"
gap — with the operator surface to run it safely, the queue operator story
(requeue dead items, gauges, admin routes, bounded listings), and the
testkit published as the 9th Maven Central artifact. One additive schema
migration (V8 retention indexes) ships with the journals; apply it in order
before upgrading — Postgres is never auto-migrated, SQLite upgrades in place
on open.

### Added

- **Journal retention engine** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — opt-in `RetentionOps` capability (`countPrunable(retention)` dry run; `prune(retention, batchSize)` returning the honest per-table `PruneResult`), user entry points `Suspendo.prune` / `Suspendo.countPrunable` (`DEFAULT_PRUNE_BATCH_SIZE = 100`), additive `V8__retention_indexes.sql` (`RETENTION_DDL_RESOURCE`; the prunable-candidates partial index on `suspendo_workflows` and the `suspendo_signals (workflow_id)` index), SQLite upgraded in place. A run is prunable only when its header is `COMPLETED`/`FAILED` **and** has been so longer than the cutoff, judged by the backend clock (Postgres `now()` in the prune SQL; SQLite's injected `Clock`); children first, header last, one transaction per run; never non-terminal runs, never `INTENT_RECORDED` side-effect intents (D12 evidence), never schedules; the retry-vs-prune race is settled by an in-transaction terminal re-check under the same lock order as `AdminWriteOps.retry` — pinned by `AbstractRetentionJournalContract` on all three backends, including a real-Postgres concurrency test ([#118](https://github.com/suspendo-dev/suspendo/issues/118), [#119](https://github.com/suspendo-dev/suspendo/issues/119), [#138](https://github.com/suspendo-dev/suspendo/issues/138), D20).
- **Guarded replay start** (`suspendo-core` + all backends) — run start is serialized with prune ([#140](https://github.com/suspendo-dev/suspendo/issues/140)): until a (re-)invoked run writes its first step, every journaled access is preceded by `Journal.touchWorkflowHeader(workflowId)` (one clock-owned `updated_at` UPDATE, no status change); a replay whose journal a prune truncated mid-flight aborts with the typed `WorkflowHistoryPrunedException` **before writing** instead of resurrecting a live header over emptied history, and a run re-invoked after a prune committed is a clean first run. Host-side finalization goes through the same guard (`WorkflowContext.finalizeRun`), `markRunning` upserts the `RUNNING` header on every backend, and the reproduction test from [#143](https://github.com/suspendo-dev/suspendo/pull/143) ships flipped to the safe outcome inside the shared `AbstractRunStartVsPruneContract` (Postgres, SQLite, testkit). Documented consequences: every touch freshens the header's `updated_at` (a run kept alive by wake-up loops stays unprunable while it keeps being re-invoked), and a fresh start on a pruned id that crashes before its first write leaves one inert empty header (D20's stated trade). Reproduced first — PR [#143](https://github.com/suspendo-dev/suspendo/pull/143) — then decided in D20 and fixed in [#150](https://github.com/suspendo-dev/suspendo/pull/150).
- **Retention operator surface** (`suspendo-ktor`, `suspendo-spring`, `suspendo-spring-boot-starter`, `suspendo-micrometer`) — Ktor `retention { }` block (`retention` required — D20 fixes no default retention; `batchSize`, `pruneInterval` default 5 minutes) hosting a drain-aware scheduled prune loop (bounded batches per tick, failing prune logged + isolated, cancelled before worker drain, fail-fast at install on a journal without `RetentionOps`); admin routes `GET {basePath}/retention/count` (dry run) and `POST {basePath}/retention/prune` (one bounded prune, per-table counts) beside the other admin routes; the Spring `SuspendoRetentionPruner` hosted in `SuspendoPollers` (cancelled before worker drain) with `suspendo.retention.enabled` (default `false`) / `retention-millis` / `batch-size` / `prune-interval-millis`; the `suspendo.retention.prunable` gauge and the `table`-tagged `suspendo.retention.pruned` counter following the `SuspendoQueueMetrics` binder pattern ([#120](https://github.com/suspendo-dev/suspendo/issues/120), PRs [#147](https://github.com/suspendo-dev/suspendo/pull/147) + [#148](https://github.com/suspendo-dev/suspendo/pull/148)).
- **Queue operator ops** (`suspendo-core` + all backends) — `QueueJournal.requeueItem(itemId)` (`REQUEUED` / `NOT_FOUND` / `NOT_TERMINAL`) puts a terminal (`FAILED`/`DEAD`) item back to `PENDING` at the FIFO tail with a fresh failure budget under the unchanged deterministic workflow id, so the next claim **resumes its journaled workflow** (completed steps skipped, the failed step re-executed); `QueueJournal.countQueueItems(queueName, status)` for bounded counts ([#122](https://github.com/suspendo-dev/suspendo/issues/122), PR [#130](https://github.com/suspendo-dev/suspendo/pull/130)).
- **Queue gauges** (`suspendo-micrometer`) — `suspendo.queue.depth` (`PENDING`) and `suspendo.queue.dead` (`DEAD`) per queue, tagged by the **registered `QueueSpec`s only** (never an unbounded tag domain), bound through the existing Ktor `metrics { }` and Spring Boot `suspendo.metrics.enabled` opt-ins ([#123](https://github.com/suspendo-dev/suspendo/issues/123), PR [#134](https://github.com/suspendo-dev/suspendo/pull/134)).
- **Queue admin routes** (`suspendo-ktor`) — `GET {basePath}/queues` (registered queues with `depth` and `dead` counts), `GET {basePath}/queues/{queueName}/items?status=&limit=`, `POST …/items/{itemId}/requeue` (`202`/`404`/`409`), `POST …/items/{itemId}/dead-letter` (`202`/`404`/`409`), `501` on a journal without `QueueJournal` ([#124](https://github.com/suspendo-dev/suspendo/issues/124), PR [#135](https://github.com/suspendo-dev/suspendo/pull/135)).
- **Update-side poller contract** (`suspendo-core` + all backends) — `UpdateJournal.lookupUpdateReply` widened to sealed `UpdateReplyLookup` (`Awaiting` / `Replied(record)` / `Missing`); `UpdateHandle.reply` raises `UpdateReplyPrunedException(updateId)` on `Missing` — vanished-after-seen is a typed failure, never a spin — while `null` stays reserved for timeout ([#139](https://github.com/suspendo-dev/suspendo/issues/139), PR [#144](https://github.com/suspendo-dev/suspendo/pull/144), D20).
- **`suspendo-test` joins the published modules** — the testkit (virtual time, crash injection, the shared journal contracts) becomes the **9th Maven Central artifact** with this release: `suspendo-core` and the Kotest runner/assertion bases on the compile classpath, `kotlinx-coroutines-test` and `kotlinx-serialization-json` runtime-only; proven with a throwaway consumer build ([#125](https://github.com/suspendo-dev/suspendo/issues/125), PR [#132](https://github.com/suspendo-dev/suspendo/pull/132)).
- **Retention guide** — [journal retention](https://suspendo-dev.github.io/suspendo-docs/retention/) on the docs site: what is pruned and what never is, the operator checklist, the scheduled/admin/manual paths, and the consequences to accept ([#121](https://github.com/suspendo-dev/suspendo/issues/121)).

### Changed

- **Queue item listings are bounded in the database** (`suspendo-core` + all backends, `suspendo-ktor`) — `QueueJournal.listQueueItems` gains an optional `limit: Int? = null` applied by the backend query (`LIMIT ?` with an explicit `ORDER BY item_id ASC` on the SQL backends; the testkit stops scanning at the limit); the admin items route passes its resolved `limit` (default 50, cap 500) down instead of trimming an unbounded result — on a 200,000-row queue the limited listing reads 50 rows (4 buffer hits) where the old path read all 200,000 ([#136](https://github.com/suspendo-dev/suspendo/issues/136), PR [#145](https://github.com/suspendo-dev/suspendo/pull/145)).
- `Suspendo.enqueueAndAwait` / `enqueueAndAwaitOrNull` now raise the typed `QueueItemPrunedException` when the awaited item row is pruned mid-await — previously an untyped `IllegalStateException`.

## 0.5.0 (2026-12-04)

Queue reliability and the question channel. Durable queues (0.4.0) gain a
per-queue failure policy with dead-lettering and a producer-side wait for an
item's outcome; workflows gain updates-with-result — ask a running workflow a
question and await the answer over the journal. Two additive schema
migrations (V6 queue failure policy, V7 update replies) ship with the
journals; apply them in order before upgrading — Postgres is never
auto-migrated, SQLite upgrades in place on open.

### Added

- **Updates-with-result engine** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — the D19 question channel the fire-and-forget signals (D17) lack: workflow side `WorkflowContext.awaitUpdate<T>(name, updateName = name)` / `awaitUpdateOrNull<T>(name, timeout, updateName = name)` (D17-shaped waits consuming the earliest `PENDING` update, yield machinery untouched) and `WorkflowContext.replyUpdate(name, reply)` journaling the reply onto the wait row (first reply wins — every replay reads the same reply per D2); producer side `Suspendo.sendUpdate(journal, workflowId, updateName, payload, idempotencyKey = null, codec, expiresAt = null)` returning `SendUpdateResult` (`Accepted` / `Duplicate(originalUpdateId)` / `WorkflowAlreadyTerminal`, mirroring `SendSignalResult`) with an `UpdateHandle` whose `reply<R>(timeout, pollInterval = 500 ms, clock, codec)` polls the durable reply column — the DBOS `get_event` pattern: a plain poll usable from HTTP handlers and tests, never a caller-side yield, and never to be called inside a workflow body (workflow-to-workflow request/response composes from two signals instead). Semantics per the D19 hard parts: early updates persist as `PENDING` bounded by `expiresAt` (DB-clock gated — an expired update is terminal, never dropped silently, never consumed late); no busy rejection — updates buffer until the run's next await point (latency is the honest price; rejection only against terminal run headers); `idempotencyKey` dedup via the D17 partial unique index across `PENDING`/consumed rows; deadlines come in pairs (caller poll bound → `null`; workflow-side wait deadline pinned once, never shifted on replay). New `UpdateJournal` capability extending `SignalJournal` (fail-fast posture as `SideEffectJournal`/`ScheduleJournal`/`SignalJournal`/`QueueJournal`), additive `V7__update_replies.sql` migration on the D17 tables (`UPDATE_REPLIES_DDL_RESOURCE`: `reply_payload`/`replied_at` on `suspendo_signal_waits`, `expires_at` on `suspendo_signals`), SQLite auto-migrated in place, testkit `InMemoryJournal` extended, pinned by `AbstractUpdateJournalContract` ([#112](https://github.com/suspendo-dev/suspendo/issues/112), D19). No new host wiring is needed — an update wait is a signal wait, so the existing signal poller (the Ktor `signals { ... }` block, or the Spring Boot `SignalPoller` opted in with a `SuspendoSignalResumer` bean) already wakes runs waiting on `awaitUpdate`; see the [updates guide](https://suspendo-dev.github.io/suspendo-docs/updates/) and the [update-roundtrip example](https://github.com/suspendo-dev/examples/tree/main/update-roundtrip).
- **`enqueueAndAwait` — producer-side wait for queue item terminal state** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — `Suspendo.enqueueAndAwait<P, R>(journal, queueName, payload, resultStepName = null, deduplicationKey = null, codec, pollInterval = 500 ms, clock)` enqueues with `Suspendo.enqueue`'s dedup semantics (`Duplicate` awaits the existing item) and suspends the caller until the item reaches a terminal state: `COMPLETED` returns the consumer's journaled result step (`step(resultStepName) { ... }`) decoded via the D7 codec, `FAILED` / `DEAD` surface as the new typed `QueueItemFailedException` (consumer failed without a policy, or past its `maxFailures` cap — `status` and `attempts` are on the exception; the consumer's own exception stays in the worker logs). `Suspendo.enqueueAndAwaitOrNull(..., timeout)` returns `null` only on clock-gated timeout (the `awaitSignalOrNull` convention, D17); both carry explicit-serializer overloads with an injectable `delay` pacing seam for virtual-time tests. The mechanism is caller-side polling of the item row — deliberately not the D17 yield machinery, since the caller is ordinary application code (HTTP handlers etc.) with no journal to replay; it must not be called inside a workflow body. New `QueueJournal.getQueueItem(itemId)` per-item read implemented by `PostgresJournal`, `SqliteJournal`, and testkit `InMemoryJournal`, pinned by `AbstractQueueJournalContract` ([#108](https://github.com/suspendo-dev/suspendo/issues/108), D18).
- **Queue failure policy** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — opt-in per-queue retry cap with dead-lettering ([#106](https://github.com/suspendo-dev/suspendo/issues/106), D18): `QueueSpec.maxFailures` (default `0` = unchanged 0.4 behavior, item `FAILED` immediately) and `QueueSpec.retryDelay` (default `1 s`, backend-clock gated). Under a positive cap a failed consumer execution returns the item to `PENDING` for re-claim after the retry delay — the attempt counter lives on the item row (`QueueItemRecord.attempts`), the deterministic workflow id `queue:<queueName>:<itemId>` never changes, so a retried item resumes the same journaled workflow instead of starting fresh; once attempts exceed the cap the item transitions to the new terminal `QueueItemStatus.DEAD`, surfaced via `listQueueItems` and excluded from `queueDepth`. New `QueueJournal.retryItem` / `QueueJournal.deadLetterItem` operations (also usable for explicit operator dead-lettering of a stuck item), pinned by `AbstractQueueJournalContract` on all backends. Postgres users apply the additive `V6__queue_item_failure_policy.sql` migration (`QUEUE_FAILURE_POLICY_DDL_RESOURCE`) before opting into `maxFailures > 0`; SQLite auto-migrates existing tables in place on open.

### Changed

- Queue FIFO claim order is now `(updated_at, item_id)` instead of `item_id` (V6 partial-index swap on Postgres, same index shape on SQLite): fresh items keep enqueue order (`updated_at == enqueued_at`), and a retried item re-enters the queue behind items enqueued before its failure instead of jumping ahead of them.

### Fixed

## 0.4.0 (2026-12-04)

Durable queues — the last big comparison-page gap — plus the D12 resolution
tooling and schedule backfill/trigger. Also the first release under the MIT
license. Three additive schema migrations (V3 schedules, V4 signals, V5
queues — plus V2 side effects from the 0.3.0 development window) ship with
the journals; apply them in order before upgrading.

### Added

- **Durable queues engine** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — optional `QueueJournal` capability (`enqueue` with `deduplicationKey` dedup returning `EnqueueResult.Accepted` / `Duplicate`, FIFO `claimNextItem` with per-queue `maxConcurrency` lease gate and expired-lease adoption, `completeItem`, `failItem`, `listQueueItems`, `queueDepth`), additive `suspendo_queue_items` table (`PostgresJournal` V5 migration `QUEUES_DDL_RESOURCE = "db/V5__create_queue_items.sql"`, `SqliteJournal` auto-provisioned schema, testkit `InMemoryJournal`), `Suspendo.enqueue<T>`, `QueueSpec<T>`, `QueuePoller` dispatching each item under deterministic `WorkflowId("queue:<queueName>:<itemId>")`, and shared `AbstractQueueJournalContract` ([#97](https://github.com/suspendo-dev/suspendo/issues/97), D18).
- **Ktor queues block** (`suspendo-ktor`) — opt-in `queues { ... }` block (`QueuesConfig` with `specs`, `scanInterval` default 200 ms, `leaseDuration` default 30 s) hosting `QueuePoller` on a dedicated supervised scope with failure isolation and drain-aware shutdown (`SuspendoQueuePollerJobKey` cancelled before worker drain, [#100](https://github.com/suspendo-dev/suspendo/issues/100), D18).
- **Spring & Spring Boot queues wiring** (`suspendo-spring`, `suspendo-spring-boot-starter`) — `SuspendoLifecycle` hosts optional `QueuePoller` beans (`SuspendoPollers`, cancelled before worker drain); Boot autoconfiguration wires `QueuePoller` from a `SuspendoQueueSpecs` bean with `suspendo.queues.scan-interval-millis` (default `200`) and `suspendo.queues.lease-duration-millis` (default `30000`) ([#100](https://github.com/suspendo-dev/suspendo/issues/100), D18).
- **Side-effect resolution ops** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-test`) — optional `SideEffectResolutionOps` capability (`listUnknownSideEffects`, `countUnknownSideEffects`, and lease-guarded `resolveCompleted` / `resolveFailed` / `allowRetry` returning `SideEffectResolutionResult` `RESOLVED` / `NOT_FOUND` / `ALREADY_RESOLVED` / `LIVE_LEASE`) implemented by `PostgresJournal`, `SqliteJournal`, and testkit `InMemoryJournal` and pinned by `AbstractSideEffectJournalContract` ([#92](https://github.com/suspendo-dev/suspendo/issues/92), D12).
- **Ktor side-effect admin routes** (`suspendo-ktor`) — `GET {basePath}/side-effects/unknown` and `POST {basePath}/side-effects/{workflowId}/{stepName}/resolve-complete`, `resolve-fail`, and `allow-retry` mounted under the existing `admin { ... }` block (`200` / `202` / `400` / `404` / `409` / `501`, [#92](https://github.com/suspendo-dev/suspendo/issues/92)).
- **Micrometer unknown side-effect gauge** (`suspendo-micrometer`) — `SuspendoSideEffectMetrics` (`MeterBinder`) and `SuspendoMetrics.unknownSideEffects` expose `suspendo.sideeffects.unknown` (base unit `side_effects`, fail-fast when the journal lacks `SideEffectResolutionOps`, [#92](https://github.com/suspendo-dev/suspendo/issues/92)).
- **Side-effect `maxKeyAge` guard** (`suspendo-core`, `suspendo-test`) — opt-in `maxKeyAge: Duration?` parameter on `WorkflowContext.sideEffect` and `WorkflowRun.sideEffect` fails fast with `SideEffectOutcomeUnknownException` even under `IDEMPOTENT_RETRY` when a persisted `INTENT_RECORDED` row is older than `maxKeyAge` ([#92](https://github.com/suspendo-dev/suspendo/issues/92), D12).
- **Schedule backfill and trigger-on-demand** (`suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-ktor`, `suspendo-test`) — bounded historical backfill (`ScheduleJournal.backfillSchedule`, `Suspendo.backfillSchedule`, `SchedulePoller.backfill` guarded by `BackfillBounds` `maxWindow` / `maxTicks` and deterministic `schedule:<id>:<epochSecond>` workflow-id dedup), on-demand schedule trigger (`ScheduleJournal.triggerSchedule`, `Suspendo.triggerSchedule`, `SchedulePoller.triggerNow` returning `TriggerScheduleResult` with `OverlapPolicy.SKIP` / `ALLOW` enforcement), and Ktor admin route `POST {basePath}/schedules/{scheduleId}/trigger` (`202` / `404` / `409` / `501`, launching registered `schedules { ... }` handlers immediately, [#93](https://github.com/suspendo-dev/suspendo/issues/93), D16).

### Changed

- **License: Apache-2.0 → MIT.** The sole copyright holder relicensed the codebase to the more permissive MIT license; versions 0.1.0–0.3.0 remain published under Apache-2.0 on Maven Central (their POMs are immutable), and every release from 0.4.0 on declares MIT.
- `SideEffectRecord` now carries nullable `createdAt: Instant? = null`, populated by `PostgresJournal`, `SqliteJournal`, and `InMemoryJournal` (source-compatible default, [#92](https://github.com/suspendo-dev/suspendo/issues/92)).

### Fixed

## 0.3.0 (2026-12-02)

Expressiveness & control — the three features that close the biggest gaps to
the incumbents: scheduled workflows, signals for human-in-the-loop flows, and
a write-ahead exactly-once side-effect primitive — plus the first detekt
rules module as the 8th published artifact. Four additive schema migrations
(V2–V4) ship with the journals.

### Added

- **Detekt rules** (`suspendo-detekt`) — new published artifact
  (`io.github.suspendo-dev:suspendo-detekt`, 8th Maven module) delivering the
  D14 Tier-1 static rule `NonDeterministicCallInWorkflow` under rule set id
  `suspendo`: auto-loaded via detekt `RuleSetProvider` SPI, flags common
  non-deterministic calls (`System.currentTimeMillis`/`nanoTime`, `java.time`
  `now`/`Clock.system*`, `Date()`, `kotlin.random.Random`/JVM random,
  `UUID.randomUUID`, `kotlinx.coroutines.delay`, `java.io`/`java.nio` file I/O,
  and `java.net`/`HttpClient` network I/O) inside `workflow { ... }` bodies
  outside `step { ... }` blocks and steers callers to `step { }` or durable APIs
  ([#78](https://github.com/suspendo-dev/suspendo/issues/78), D14).
- Write-ahead side-effect primitive (`WorkflowContext.sideEffect(name, idempotencyKey, onUnknownOutcome, timeout, retry) { persistedKey -> ... }`, D12) — journals an `INTENT_RECORDED` row with a pinned idempotency key before dispatching external work and records `COMPLETED(payload)` after. On replay with a persisted intent and unknown outcome (W2–W4), the default `SideEffectRecoveryPolicy.FAIL_WITH_MANUAL_RESOLUTION` fails closed with `SideEffectOutcomeUnknownException` (carrying `workflowId`, `stepName`, and `idempotencyKey`) instead of silently double-executing; opt-in `SideEffectRecoveryPolicy.IDEMPOTENT_RETRY` re-executes with the exact persisted key when the remote API deduplicates by key.
- Optional `SideEffectJournal` backend capability implemented by `PostgresJournal` (additive migration `db/V2__create_side_effect_journal.sql` / `SIDE_EFFECT_JOURNAL_DDL_RESOURCE`), `SqliteJournal` (auto-provisioned in `db/V1__create_sqlite_journal.sql`), and testkit `InMemoryJournal`, pinned by `AbstractSideEffectJournalContract` (D13 semantic JSON equality) and `TestWorkflowEngine`'s `WorkflowRun.sideEffect` crash-injection support.
- Scheduled workflows engine slice (`ScheduleSpec`, `ScheduleTrigger.Cron` / `ScheduleTrigger.OneShot`, `CronExpression` 5-field cron parser with `ZonedDateTime` DST handling, `OverlapPolicy.SKIP` / `ALLOW`, `MissedRunPolicy.SkipMissed` / `FireOnceLatest(catchupWindow)`, `Suspendo.applySchedules(journal, specs, clock)` startup reconciliation, and `SchedulePoller` with deterministic `schedule:<id>:<epochSecond>` workflow ids, [#80](https://github.com/suspendo-dev/suspendo/issues/80), D16).
- Optional `ScheduleJournal` backend capability implemented by `PostgresJournal` (additive migration `db/V3__create_schedules.sql` / `SCHEDULES_DDL_RESOURCE`, `FOR UPDATE SKIP LOCKED` + DB-clock `now()` claim gate), `SqliteJournal` (auto-provisioned in `db/V1__create_sqlite_journal.sql`, `BEGIN IMMEDIATE` serialization), and testkit `InMemoryJournal`, pinned by `AbstractScheduleJournalContract`.
- Signals / external events engine slice (`YieldReason.Timer` / `YieldReason.Signal` on `WorkflowYieldedException` outside `SuspendoException`, `WorkflowContext.awaitSignal<T>` / `awaitSignalOrNull<T>(name, timeout)` / `awaitSignalOrNull<T>(name, deadline)`, producer `Suspendo.sendSignal<T>(journal, workflowId, signalName, payload, idempotencyKey, codec)` with D7 `StepCodec` payloads and `SendSignalResult.Accepted` / `Duplicate` / `WorkflowAlreadyTerminal`, `DuplicateSignalWaitException`, and read-only at-least-once `SignalPoller` wakeup loop, [#81](https://github.com/suspendo-dev/suspendo/issues/81), D17).
- Optional `SignalJournal` backend capability implemented by `PostgresJournal` (additive migration `db/V4__create_signals.sql` / `SIGNALS_DDL_RESOURCE` with `suspendo_signals` + `suspendo_signal_waits`, `FOR UPDATE SKIP LOCKED` FIFO claim, and DB-clock `now()` deadline gate), `SqliteJournal` (auto-provisioned in `db/V1__create_sqlite_journal.sql`, `BEGIN IMMEDIATE` serialization), and testkit `InMemoryJournal`, pinned by `AbstractSignalJournalContract` (D13 semantic JSON equality).
- **Ktor plugin** (`suspendo-ktor`) — opt-in `schedules { ... }` block (reconciles specs via `Suspendo.applySchedules` at startup and hosts `SchedulePoller` with drain-aware shutdown), opt-in `signals { ... }` block (hosts `SignalPoller` with isolated resumptions and drain-aware shutdown), and minimal schedule admin routes (`GET {basePath}/schedules`, `POST {basePath}/schedules/{scheduleId}/pause`, `POST {basePath}/schedules/{scheduleId}/resume`) under the existing `admin { ... }` block ([#82](https://github.com/suspendo-dev/suspendo/issues/82)).
- **Spring & Spring Boot starter** (`suspendo-spring`, `suspendo-spring-boot-starter`) — `SuspendoLifecycle` hosts optional `SchedulePoller` / `SignalPoller` beans (`SuspendoPollers`, cancelled before worker drain); Boot autoconfiguration wires both pollers from `SuspendoScheduleHandlers` / `SuspendoSignalResumer` beans with `suspendo.schedules.scan-interval-millis` and `suspendo.signals.scan-interval-millis` (default `5000`) while keeping schedule declaration in application code (`Suspendo.applySchedules`) ([#82](https://github.com/suspendo-dev/suspendo/issues/82)).

### Changed

### Fixed

## 0.2.0 (2026-12-01)

Robustness and reach on top of the 0.1.0 core: per-step execution timeouts,
a fix for the deleted-step re-claim loop, health indicators for Spring,
a stabilized Micrometer integration published as the 7th artifact, and a
Dokka API reference.

### Added

- Per-step execution timeout — opt-in `timeout` on a step bounds the step's
  execution window; an overrun cancels the block and journals a retryable
  `Failed` with `StepTimedOutException`, so a hung step retries with backoff
  instead of holding its lease forever. `Duration.INFINITE` (the default)
  keeps the exact pre-0.2.0 semantics ([#61](https://github.com/suspendo-dev/suspendo/pull/61), D11).
- Spring health indicators — `SuspendoHealth` for plain Spring and
  `SuspendoHealthIndicator` for the Boot actuator `HealthEndpoint`: worker
  state, journal reachability and step counts in one probe
  ([#63](https://github.com/suspendo-dev/suspendo/pull/63)).
- Dokka API reference generation for the six published modules (`./gradlew dokkaGenerate`).
- **Micrometer** (`suspendo-micrometer`) — stabilized and published as the 7th Maven artifact (`io.github.suspendo-dev:suspendo-micrometer`): `SuspendoJournalMetrics` (`MeterBinder`) and `SuspendoMetrics.journalStatusCounts` expose `suspendo.journal.steps` gauges (base unit `steps`, `status` tag `RUNNING` / `COMPLETED` / `FAILED`, optional extra tags).
- **Ktor plugin** (`suspendo-ktor`) — opt-in `metrics { registry = ...; tags = ... }` block with optional (`compileOnly`) `suspendo-micrometer` dependency.
- **Spring Boot starter** (`suspendo-spring-boot-starter`) — opt-in Micrometer auto-binding gated by `suspendo.metrics.enabled=true` with optional (`compileOnly`) `suspendo-micrometer` dependency.

### Changed

### Fixed

- `publishToMavenLocal` no longer requires signing keys for non-SNAPSHOT versions — the documented getting-started bootstrap works without any signing setup.
- Deleted step + in-flight run → infinite re-claim loop in `PostgresWorker` —
  a minimal workflow run-header now distinguishes journal runs, so a deleted
  step can no longer be re-claimed forever
  ([#62](https://github.com/suspendo-dev/suspendo/pull/62), [#60](https://github.com/suspendo-dev/suspendo/issues/60)).

## 0.1.0 (2026-11-30)

First usable milestone: a durable step engine with Postgres and SQLite journals,
a Ktor plugin, admin/observability endpoints, Micrometer gauges, Spring and Boot
starter integrations, and a testkit for crash simulation.

### Features

Core engine (`suspendo-core`):

- Durable step engine — a workflow is split into `suspend` steps; every
  completed step is journaled, and after a crash completed steps are skipped on
  replay so execution resumes exactly where it stopped ([#12](https://github.com/suspendo-dev/suspendo/pull/12)).
- Step payload codec with a default JSON implementation — step arguments and
  results are persisted into the journal and survive a restart
  ([#11](https://github.com/suspendo-dev/suspendo/pull/11)).
- Per-step retry policies with journaled attempts — opt-in exponential backoff
  on a per-step basis, with every attempt recorded for replay
  ([#17](https://github.com/suspendo-dev/suspendo/pull/17)).
- Durable timers — `delayUntil(...)` sleeps that survive crashes, driven by a
  journal-backed timer poller ([#16](https://github.com/suspendo-dev/suspendo/pull/16)).
- Unified exception hierarchy — library failures extend `SuspendoException`, so
  application code catches one exception type instead of implementation details
  ([#22](https://github.com/suspendo-dev/suspendo/pull/22)).
- Testkit (`suspendo-test`) — virtual clock, a `runWorkflow` helper and crash
  simulation that kills a worker mid-workflow, so recovery paths are testable
  without real infrastructure ([#14](https://github.com/suspendo-dev/suspendo/pull/14)).

### Integrations

- **Ktor plugin** (`suspendo-ktor`) — workflow workers start and stop with the
  application and shut down drain-aware: in-flight runs finish before the
  process exits ([#15](https://github.com/suspendo-dev/suspendo/pull/15)).
  Read-only admin routes list runs over HTTP
  ([#30](https://github.com/suspendo-dev/suspendo/pull/30)); admin write
  operations retry or kill a run, built on the lease primitives
  ([#32](https://github.com/suspendo-dev/suspendo/pull/32)).
- **Ktor plugin** (`suspendo-ktor`) — opt-in `timers { ... }` block runs the
  durable-sleep poller with the application: started at startup, cancelled
  before the workers drain, resumption failures isolated from the scan loop
  ([#36](https://github.com/suspendo-dev/suspendo/pull/36)).
- **Postgres journal** (`suspendo-postgres`) — journal storage on your existing
  Postgres with transactional step completion
  ([#13](https://github.com/suspendo-dev/suspendo/pull/13)). Lease-based
  recovery adopts runs orphaned by a crashed worker (`SKIP LOCKED`, DB clock
  only) ([#21](https://github.com/suspendo-dev/suspendo/pull/21)); a run
  listing read API exposes history for observability
  ([#27](https://github.com/suspendo-dev/suspendo/pull/27)).
- **SQLite journal** (`suspendo-sqlite`) — a lightweight second backend for
  tests and small deployments: counts, timers and serialized-writer claims
  ([#29](https://github.com/suspendo-dev/suspendo/pull/29)).
- **Micrometer** (`suspendo-micrometer`) — journal and workflow status gauges
  (active / in-flight / failed) ready to export to your metrics stack
  ([#24](https://github.com/suspendo-dev/suspendo/pull/24)).
- **Spring** (`suspendo-spring`, `suspendo-spring-boot-starter`) — a
  `SmartLifecycle` worker host that starts and drains workers with the Spring
  application context ([#31](https://github.com/suspendo-dev/suspendo/pull/31)),
  plus a Boot autoconfiguration starter with properties binding
  ([#33](https://github.com/suspendo-dev/suspendo/pull/33)).

### Documentation

- Documentation site at [suspendo-dev.github.io/suspendo-docs](https://suspendo-dev.github.io/suspendo-docs/):
  getting-started guide ([#19](https://github.com/suspendo-dev/suspendo/issues/19))
  plus per-module pages — step engine, Ktor plugin, Postgres journal, SQLite
  backend, metrics, run listing, Spring integration — alongside the landscape
  review, design notes and roadmap.

### Infrastructure

- CI on every pull request: Kotest test suite, strict detekt (`maxIssues: 0`,
  warnings as errors) and a coverage floor gate (raised to 0.70; actual line
  coverage 0.91).
- Maven publish wiring so modules can be consumed locally via Maven Local
  ([#23](https://github.com/suspendo-dev/suspendo/pull/23)).
- Pull request template with a mandatory "How it was verified" section.
