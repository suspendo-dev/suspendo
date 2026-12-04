# AGENTS.md — working conventions for Suspendo

This file is the operating manual for anyone (human or agent) working on this
repository. Read it before your first change. The project targets
**LLM-written code**: precise issues, small PRs, mechanical verification —
read [CONTRIBUTING-style rules](#contribution-protocol) and follow them exactly.

## What this project is

**Suspendo** — an embedded, coroutine-native durable execution library for
Kotlin. Long-running work is split into `suspend` steps; every completed step
is journaled; after a crash the workflow resumes from exactly where it
stopped — completed steps are skipped, not re-run.

Positioning: **coroutine-native, embedded (Postgres), Ktor-first**.
One-line pitch: *suspend a step, survive a crash.*

## Where things live

| Artifact | Location |
|---|---|
| Code (this repo) | Gradle multi-module — published: `suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-ktor`, `suspendo-spring`, `suspendo-spring-boot-starter`, `suspendo-micrometer`, `suspendo-detekt`; internal: `suspendo-test` (testkit), `suspendo-bench` (JMH) |
| Examples (different DBs / frameworks) | repo [suspendo-dev/examples](https://github.com/suspendo-dev/examples) — not here |
| Documentation site | repo [suspendo-dev/suspendo-docs](https://github.com/suspendo-dev/suspendo-docs) → https://suspendo-dev.github.io/suspendo-docs/ |
| Landscape review / design notes / roadmap | docs site, sections *Landscape*, *Design notes*, *Roadmap* |
| Task slicing | GitHub issues in this repo, grouped into milestones (`M1`–`M8` closed so far); the current wave is in the *Current state* section at the end of this file |

Design decisions are numbered (D1–D19) in the docs-site *Design notes*. When a
decision changes or is made, update the design notes in the same change —
stale design docs are treated as a bug.

## Build & verify

```bash
./gradlew build                     # compile + Kotest tests + detekt (strict) + per-module coverage gate
./gradlew build jacocoTestReport     # what CI runs (adds the XML coverage reports)
./gradlew :suspendo-core:test       # one module's tests only
```

The build must stay **green** before every push:

- detekt: `maxIssues: 0`, `warningsAsErrors: true` — any finding fails the
  build. Config (`config/detekt/detekt.yml`) changes require an issue first.
- Coverage: a **JaCoCo gate per module** — `jacocoTestCoverageVerification`
  (line floor 0.80) is finalized into every module's `check`, so a plain
  `./gradlew build` enforces it and CI fails below it. XML reports →
  `<module>/build/reports/jacoco/test/jacocoTestReport.xml`. There is **no
  Kover task** in this repository (Kover was evaluated and rejected — see the
  note in `suspendo-core/build.gradle.kts`); never ask an agent to run
  `koverVerify`, it does not exist.

Note for fresh clones: run `gradle wrapper` once with any local Gradle to
generate `./gradlew` if it is missing.

## Code conventions

- **Language**: all code, comments, KDoc, issues, PRs, commit messages —
  English. (Russian is used in private coordination repos, never here.)
- Packages: `dev.suspendo.<module>`.
- Public API: explicit visibility modifiers, KDoc on every public symbol,
  `@JvmInline value class` for identifier types.
- Tests: **Kotest** (`FunSpec`), one spec per behavior/protocol, no JUnit-style
  assertion libraries in production tests. New functionality ships with tests
  in the same PR — no exceptions.
- Exceptions in library code carry messages; no swallowed exceptions; no
  `TODO()` without a linked GitHub issue.
- `suspendo-core` imports **no framework and no JDBC/JPA types** — the only
  allowed third-party deps are kotlinx libraries. Storage and framework
  integration live in their own modules.

## Documentation sync (mandatory)

- Any change to public API, behavior, or a design decision (D1–D19) must update
  the docs site **in the same change**: clone
  [suspendo-dev/suspendo-docs](https://github.com/suspendo-dev/suspendo-docs),
  edit the page, push — its Pages deploy is automatic. Reference the docs PR
  in the code PR description.
- New user-facing module or feature → add a section on the docs site before
  the code PR merges (a stub is acceptable; a missing section is not).
- Roadmap checkboxes on the docs site get updated when a task closes.

## Coverage & tests policy

- Every new engine behavior needs a Kotest spec; protocol changes extend the
  shared journal contract spec in `suspendo-test`.
- The coverage floor is a hard CI gate: if your PR drops coverage below the
  floor, add tests — never weaken the gate without an issue and orchestrator
  approval.

## Contribution protocol

- **One problem per PR.** A PR resolves exactly one issue: branch
  `m<milestone>/<issue-number>-<short-slug>` (e.g. `m8/112-updates`; release
  PRs use `release/<version>`), PR body starts with `Closes #N`.
- **PR title**: Conventional Commits — `feat(core): ...`, `feat(postgres): ...`,
  `fix(ktor): ...`, `test(test): ...`, `docs: ...`.
- **PR body**: use the template. The *How it was verified* section is
  mandatory — list the commands you ran and their results (a PR without it is
  incomplete; CI/review will bounce it).
- Write or reproduce the failing test first where practical; fix the cause,
  and check whether the same cause breaks anything nearby.
- Keep the diff focused on the issue's files; unrelated refactors go in their
  own PR.
- If a change needs a design decision you cannot make, stop and ask in the
  issue thread — do not guess.

### Files owned by the orchestrator (do not touch without a task)

- root `build.gradle.kts`, `settings.gradle.kts` (add a module only if your
  issue says so, then note it in the PR)
- `.github/` workflows and templates, `config/detekt/detekt.yml`
- `AGENTS.md`, this section, milestone/label administration

### Release secrets

The release workflow (`.github/workflows/release.yml`, trigger: tags `v*`)
reads these repository secrets and passes them to Gradle as `ORG_GRADLE_PROJECT_…`
properties (vanniktech publishing convention). They live in
**Settings → Secrets and variables → Actions** — never commit the values:

| Repository secret | Purpose |
|---|---|
| `ORG_GRADLE_PROJECT_mavenCentralUsername` | Central Portal user token (username part) |
| `ORG_GRADLE_PROJECT_mavenCentralPassword` | Central Portal user token (password part) |
| `ORG_GRADLE_PROJECT_signingInMemoryKey` | ASCII-armored private GPG key (`gpg --export-secret-keys --armor <key id>`) |
| `ORG_GRADLE_PROJECT_signingInMemoryKeyPassword` | The GPG key's passphrase (only if the key has one) |
| `ORG_GRADLE_PROJECT_signingInMemoryKeyId` | Signing key id in the **8-hex short form** — required, see *Release mechanics* below |

All five are set. The namespace `io.github.suspendo-dev` is verified on the
Central Portal.

### Merge policy

**Internal PRs** (authored by our agents via the project account): merged by
the **orchestrator** once CI is green, the diff matches the issue scope, and
the verification section is plausible. There is no human review layer here by
design — the CI gates (tests + detekt strict + coverage floor) are the review.

**External PRs** (from anyone outside the project account): **the owner
(`@Inf1um`) is the reviewer.** CODEOWNERS (`* @Inf1um`) + branch protection
require the owner's approval on every PR, and a non-collaborator cannot
approve their own contribution — so an external PR physically cannot merge
without the owner's review. The orchestrator and agents must NEVER merge or
admin-bypass an external PR; if one arrives, label it and notify the owner.

`main` is branch-protected: pull request + green `build` check + owner
approval required, force-push and deletion disabled. The orchestrator retains
an admin bypass for internal hotfixes and internal PR merges — use it
sparingly and never for external contributions.

Merging mechanics: `gh pr merge <N> --squash --admin` — do **NOT** pass
`--delete-branch` in the same call: when the merge is rejected (e.g. "head
branch out of date"), gh still deletes the head branch, which closes the PR
and loses the ref (incident 2026-12-01, PR #64 — recovered from
`pull/64/head`). Delete the branch in a separate call after the merge is
confirmed, and re-point the PR at a restored branch (`git fetch origin
pull/N/head`) if this ever happens again.

Release mechanics (incidents 2026-12-01 tag v0.2.0, 2026-12-04 tag v0.5.0):

- A tag's workflow run executes the release.yml **from the tag's commit** —
  fixes merged to main after the tag was cut do not apply to that run. Cut
  the tag only from a main HEAD that already contains every CI fix you rely
  on.
- `signingInMemoryKeyId` must be the **8-hex short form** (`C1D39519`):
  the signatory rejects the 16-hex short id ("must be in a valid form").
  The canonical id forms live in `zcode-hub/tmp/release-keys2/keyid.txt`
  (8-hex / 16-hex short / full fingerprint `5DDF9BE3…D39519`).
- `gh secret set NAME --body -` stores a **literal dash**, not stdin —
  use `--body "value"` or pipe stdin WITHOUT `--body`. A wrong secret
  value surfaces only as a masked `given value: ***` in CI logs; when a
  signing failure repeats after re-setting a secret, reproduce locally
  first (`ORG_GRADLE_PROJECT_signingInMemoryKey=… ./gradlew
  :suspendo-core:signMavenPublication`) — the local error prints the value.
- Maven Central can answer **429 Too Many Requests** to the release runner
  while Gradle resolves Dokka/plugin artifacts (tag v0.5.0: the build died
  in `:suspendo-core:dokkaGeneratePublicationHtml` 19 s in). That failure
  happens **before any publish task**, so nothing was uploaded — confirm it
  in the log (no `publishMavenPublicationToMavenCentralRepository` line,
  no "Uploaded bundle to Central Portal" line), wait a minute or two, then
  `gh run rerun <run-id> --failed`. If a run fails **after** the "Uploaded
  bundle" line, the deployment already exists on the Portal: check its
  state there before re-running.

### Task sizing (project rule)

- **One issue = one small PR.** Target diff ≤ ~400 changed lines. If an issue
  grows beyond that mid-flight, stop, land what is testable, and split the
  remainder into a follow-up issue — never grow the PR.
- New tasks are sliced **ahead of demand**: the orchestrator keeps at least
  2–3 ready-to-start issues queued per wave. Sources: the roadmap (docs
  site), design-notes open questions, and follow-ups discovered during
  merges. Every task becomes an issue with acceptance criteria **before** an
  agent starts.
- A task starts only when its dependencies are merged into `main`.
- **Verify an issue before launching it.** Every command, task name, file
  path and signature in a new issue must be checked against the repository
  (`./gradlew tasks`, the CI workflow, the real sources), and every "as X
  already does" claim must be read out of X. An issue that names a gate
  which does not exist costs every agent that picks it up (2026-12-05:
  `koverVerify` in #119–#125; "as the other binders do" in #123).

### Review rules (orchestrator, learned the hard way)

- **Bound at the query.** A listing or scan that is exposed over HTTP or
  polled by a gauge applies its limit in the backend query (`LIMIT`), never
  with `take()` on an unbounded result (#136 — the queue items route).
- **A feature that deletes data is reviewed against every path that can
  bring the deleted thing back**, not only the documented operator path
  (#140 — `AdminWriteOps.retry` was guarded; a directly re-invoked terminal
  id was not).
- **An agent's "done" is a claim.** Read the diff of anything that is hard
  to undo (deletes, leases, publishing config) before merging; the race test
  in #137 caught a real bug in its own first draft only because the issue
  demanded a failing test per invariant.

## Worktree mechanics (agent sessions)

Agent sessions work in **isolated git worktrees** so parallel tasks never share
a build directory:

```bash
cd C:/Users/User/zcode-hub/repos/suspendo
git fetch origin
git worktree add C:/Users/User/zcode-hub/worktrees/suspendo-<issue> -b m<N>/<issue>-<slug> origin/main
cd C:/Users/User/zcode-hub/worktrees/suspendo-<issue>
./gradlew build          # gradlew is committed; iterate here
```

- Before pushing: `git fetch origin && git rebase origin/main` (main moves —
  other tasks land in parallel). On conflicts with another in-flight branch,
  prefer rebasing; if the conflict is a shared-file collision, coordinate through the
  orchestrator.
- **gradlew exec bit**: adding a new Gradle project from Windows loses the
  execute bit — CI fails with `./gradlew: Permission denied` (exit 126).
  Before pushing any PR that adds a `gradlew`, run
  `git update-index --chmod=+x <project>/gradlew` (hit twice: library
  5bf6179, examples da7cbc9).
- Push and open the PR from the worktree; then clean up:
  `git worktree remove <path>` from the main clone.
- **The docs repo (`suspendo-docs`) follows the same rule**: doc edits happen
  on a branch via a worktree of `C:/Users/User/zcode-hub/repos/suspendo-docs`
  — never by checking out branches in its main clone (lesson 2026-11-30:
  a shared docs checkout lost a push to a stale agent branch).
- **PR bodies must contain the closing keyword as plain text** (`Closes #12`);
  wrapping it in a markdown link suppresses GitHub's auto-close.

## Current state (2026-12-05 — PAUSED by owner: M9 functional scope complete at 12 of 13, nothing in flight)

- **M1 — minimal durable core: DONE** (released in 0.1.0). Step engine (D2),
  payload codec (D7), retries (D8 — opt-in per step), durable sleep (D4),
  lease recovery (D5 — SKIP LOCKED, DB-clock only), ktor plugin (D6,
  drain-aware), testkit (virtual clock, crash injection), example app.
- **M2 — operability: DONE** (released in 0.1.0). Unified `SuspendoException`
  hierarchy (#22; `WorkflowYieldedException` deliberately OUTSIDE it —
  internal control flow, see KDoc), SQLite backend (#29), Spring host (#31) +
  Boot starter (#33), admin read (#30) / write (#32), run listing (#27),
  native Postgres TimerJournal (#37), JMH benchmarks (#39), docs site.
- **M3 — robustness & reach: DONE** (released in **0.2.0**, 2026-12-01).
  Per-step timeout (D11), run-header re-claim fix, spring health, micrometer
  as the 7th artifact, shared timer contract + D13 payload contract, Dokka
  API reference at /suspendo-docs/api/, announcement draft in-repo (#54,
  excluded from the site build — publishing is the owner's call), examples
  on released coordinates, design docs D9/D10/D12 + investigations
  D14/D15. Release-mechanics post-mortem lives in the "Release mechanics"
  bullet above.
- **M4 — expressiveness & control: DONE** (released in **0.3.0**, 2026-12-02).
  Scheduled workflows (#86 — `ScheduleJournal`, `applySchedules` startup
  reconcile, V3 migration, SKIP LOCKED exactly-once fire, SKIP/ALLOW overlap,
  SkipMissed/FireOnceLatest), signals (#87 — sealed `YieldReason`,
  `awaitSignal`/`awaitSignalOrNull`, `sendSignal` with dedup/FIFO/PENDING/
  TIMED_OUT, V4 migration), exactly-once side effects (#85 —
  `WorkflowContext.sideEffect` write-ahead intent, fail-closed
  `SideEffectOutcomeUnknownException`, opt-in `IDEMPOTENT_RETRY`, V2
  migration), suspendo-detekt as the 8th artifact (#84 —
  `NonDeterministicCallInWorkflow`), Ktor `schedules { }`/`signals { }`
  blocks + Spring poller autoconfiguration + admin schedule routes (#88),
  docs guides (scheduled-workflows, signals) + comparison page, approval-gate
  example (kill mid-await → restart → still WAITING → approve). Designs D16
  and D17 precede the engines; M4 milestone closed, all issues #75–#83 done.
- **M5 — durable queues & resolution ops: DONE** (released in **0.4.0**,
  2026-12-04). D18 queues design (GO), side-effect resolution ops (#95 —
  `SideEffectResolutionOps`, admin unknown-outcome routes,
  `suspendo.sideeffects.unknown` gauge, `maxKeyAge` guardrail), schedule
  backfill + admin trigger-on-demand (#96), announcement draft refreshed
  to 0.3.0 (still draft-only). M5 milestone closed, #91–#94 done.
- **M6 — durable queues: DONE** (released in **0.4.0**, 2026-12-04). Queues
  engine (#99 — `QueueJournal`, V5 migration, `Suspendo.enqueue` with dedup,
  `QueueSpec` consumers on `QueuePoller`, per-queue `maxConcurrency` lease
  gates, FIFO SKIP LOCKED), Ktor `queues { }` + Spring autoconfiguration
  (#102), docs queues guide, queue-worker example (#14 — kill mid-job →
  restart → exactly-once + FIFO drain, live-verified). M6 milestone closed,
  #97/#100/#101 done.
- **M7 — updates & queue polish: DONE** (released in **0.5.0**, 2026-12-04).
  D19 updates design (GO), queue failure policy (#110 —
  `QueueSpec.maxFailures` / `retryDelay`, attempt counter on the item row,
  terminal `QueueItemStatus.DEAD`, V6 migration, FIFO claim order
  `(updated_at, item_id)`), `enqueueAndAwait` (#111 — caller-side polling of
  the item row, typed `QueueItemFailedException`, `QueueJournal.getQueueItem`),
  announcement draft refreshed to 0.4.0 (still draft-only). M7 milestone
  closed, #105–#108 done.
- **M8 — updates-with-result: DONE** (released in **0.5.0**, 2026-12-04).
  Updates engine (#113 — `UpdateJournal` extending
  `SignalJournal`, V7 migration on the D17 tables, `awaitUpdate` /
  `replyUpdate` workflow-side, `sendUpdate` + `UpdateHandle.reply`
  producer-side, five D19 hard parts tested on real Postgres), docs updates
  page (#114 — no new poller wiring, `SignalPoller` already wakes update
  waits), update-roundtrip example (examples PR #16 — kill mid-await →
  restart → still waiting, live-verified). M8 milestone closed,
  #112/#114/#115 done.
- **0.5.0 release train: DONE** (2026-12-04). Release PR #117 (CHANGELOG
  flip, version, README — also fixed the M3-era Roadmap paragraph and the
  Postgres schema sentence), tag `v0.5.0` on f8daef5, release run green on
  attempt 2 (attempt 1 hit a Maven Central 429 — see *Release mechanics*),
  repo1 verified for all 8 artifacts, GitHub Release published, next-cycle
  PR #127 (`0.6.0-SNAPSHOT` + fresh `Unreleased`), examples pin flip
  (`update-roundtrip` → released 0.5.0), docs sweep (0.5.0 coordinates;
  M7/M8 headers; fixed a wrong "License: Apache-2.0" line on the docs
  landing page and 0.2.0-era banners on index/metrics).
- **M9 — retention, queue ops & reach: PAUSED, functional scope COMPLETE**
  (12 of 13 closed; milestone #9). Done: D20 design (#118 + the #140
  third-hard-part decision, docs PRs #65/#73), retention engine (#119, PR
  #137), retention wiring (#120, PRs #147 Ktor + #148 Spring/Micrometer),
  `requeueItem` + `countQueueItems` (#122, PR #130), queue gauges (#123,
  PR #134), queue admin routes (#124, PR #135), bounded `listQueueItems(limit)`
  (#136, PR #145), SQLite `RetentionOps` + the contract on a third backend
  (#138, PR #146), update-side `UpdateReplyPrunedException` (#139, PR #144),
  run-start-vs-prune hardening (#140 — reproduced in PR #143, fixed by
  **guarded replay start** in PR #150: `Journal.touchWorkflowHeader` before
  every journaled access until the first `markRunning`, typed
  `WorkflowHistoryPrunedException` on a pruned-mid-replay invocation,
  host-side finalization guarded via `WorkflowContext.finalizeRun`,
  `markRunning` upserts the `RUNNING` header on every backend),
  `suspendo-test` in `publishedModules` (#125, PR #132), announcement draft
  refresh (#126). Open in the milestone: **#149** (wire the
  run-start-vs-prune contract on SQLite — the engine's third backend; split
  from #150 under the sizing rule) and **#121** (the retention guide —
  written last so it documents the final semantics). The 0.6.0 release
  train follows those two (all former blockers landed); expect 9 artifacts.
- Infra: CI on every PR (Kotest + strict detekt + JaCoCo per-module floor
  0.80), release workflow on `v*` tags (publishAndReleaseToMavenCentral with
  ORG_GRADLE_PROJECT_mavenCentralUsername/Password + signingInMemoryKey/
  Password/Id secrets — the key id secret is the 8-hex form C1D39519),
  branch protection: PR + green `build` check +
  CODEOWNERS owner review for EXTERNAL PRs (never bypassed); internal PRs
  merge via --admin on green CI per the merge policy, PR template with
  mandatory verification section, worktree protocol for ALL repos
  (library + docs + examples), plain-text `Closes #N` in PR bodies.
- Entry point for a new session: **the owner paused the pipeline on
  2026-12-05** ("pause when finish current subagents") — every in-flight
  agent finished and its work was merged; nothing is running. **Do not
  launch anything until the owner says to continue.** State: M1–M8 closed;
  **0.5.0** is the current Maven Central release (8 artifacts, MIT);
  `main` is at `0.6.0-SNAPSHOT` carrying the whole M9 functional scope
  (retention on all three backends + guarded replay start, queue operator
  surface, `suspendo-test` ready to publish). M9 is at 12 of 13 (see
  above). On resume, in this order: #149 (SQLite contract wiring, small) →
  #121 (retention guide) → roadmap/milestone close → CHANGELOG `Unreleased`
  entries for the whole milestone → the 0.6.0 release train (same playbook
  as 0.5.0 — merge the examples pin flip BEFORE the next-cycle PR, because
  examples CI publishes library `main` to Maven Local; expect 9 artifacts
  this time, `suspendo-test` included). Verify #149 and #121 are still open
  and re-check the shared `Journal`/journals files before launching —
  a resumed wave must branch from the `main` that exists then.
  Candidates after M9: read-only query API and update-with-start
  (deferred by D19), outbound workflow events (DBOS `set_event` shape),
  queue priority / rate limits / bounded-depth rejection (deferred by
  D18), versioning tooling (D10), web console, announcement publish
  (owner's call — the 0.5.0-era draft in docs/announcement.md), and the
  API-consistency backlog #131 (duration types, typed step results, the
  binders' fail-fast exception — needs a design note before slicing).
- **License: MIT** (relicensed from Apache-2.0 by the sole copyright holder;
  versions 0.1.0–0.3.0 remain Apache-2.0 on Maven Central — POMs immutable).
  LICENSE files exist in all three repositories.
- If this section is stale — it is your first task to fix it.
