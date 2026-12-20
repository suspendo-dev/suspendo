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
| Code (this repo) | Gradle multi-module — published (9 artifacts on Maven Central; `suspendo-console` joins as the 10th on the 0.12.0 train): `suspendo-core`, `suspendo-postgres`, `suspendo-sqlite`, `suspendo-ktor`, `suspendo-console`, `suspendo-spring`, `suspendo-spring-boot-starter`, `suspendo-micrometer`, `suspendo-detekt`, `suspendo-test` (testkit); internal: `suspendo-bench` (JMH) |
| Examples (different DBs / frameworks) | repo [suspendo-dev/examples](https://github.com/suspendo-dev/examples) — not here |
| Documentation site | repo [suspendo-dev/suspendo-docs](https://github.com/suspendo-dev/suspendo-docs) → https://suspendo-dev.github.io/suspendo-docs/ |
| Landscape review / design notes / roadmap | docs site, sections *Landscape*, *Design notes*, *Roadmap* |
| Task slicing | GitHub issues in this repo, grouped into milestones (`M1`–`M20` closed); the current wave is in the *Current state* section at the end of this file |

Design decisions are numbered (D1–D25) in the docs-site *Design notes*. When a
decision changes or is made, update the design notes in the same change —
stale design docs are treated as a bug.

## Build & verify

```bash
./gradlew build                     # compile + Kotest tests + detekt (strict) + per-module coverage gate
./gradlew build jacocoTestReport     # what CI runs (adds the XML coverage reports)
./gradlew :suspendo-core:test       # one module's tests only
./gradlew :suspendo-core:pitest     # mutation testing of one module — slow; nightly and release gate only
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
- CI policy (owner's rule, 2026-12-06): checks that run on every PR are
  fast and deterministic — tests, detekt, the coverage floor (about 2–3
  minutes). **Heavy checks run only on a schedule and as a release gate,
  never per PR**: mutation testing (PIT), JDK/OS and framework
  compatibility matrices, flake repeaters, soak runs, published-artifact
  smoke tests. They live in `.github/workflows/heavy.yml` (nightly at 03:00
  UTC, on manual dispatch, and called by `release.yml` before publishing). A
  new heavy check goes there; only a fast, deterministic check goes into
  `ci.yml`.
- Heavy checks, what gates what: the **required** entries are the ubuntu/JDK
  21 build and every module's mutation floor. The **report-only** entries are
  the experimental builds (ubuntu/JDK 25, Windows — no Docker there, so the
  Postgres specs are skipped on purpose), the flake repeater (three modules'
  suites, five runs each) and the action-pin audit. The orchestrator reads the
  latest *Heavy checks* run every cycle: a failed required entry is a bug in
  the code or the tests and gets an issue immediately; a failed report-only
  entry gets a test issue in the current test-strength milestone, or — for
  the pin audit — a by-hand bump (see *Dependencies*).
- Mutation testing: `./gradlew :<module>:pitest` (not part of `build`). The
  plugin, the per-module test-strength floors and the per-module PIT timeout
  (`timeoutConstInMillis`) live in one place, the `mutationTargets` map in the
  root `build.gradle.kts`; `suspendo-postgres` (cold Testcontainers start,
  image pull included) and `suspendo-sqlite` (slow file-backed specs) carry a
  bigger timeout than the in-memory 5 s (#202). A failed floor means
  tests were removed or behaviour changed without a test noticing — fix the
  tests or the code, **never lower a floor to make a run green**; raise one
  when tests improve. `suspendo-test` has no floor (its contract classes are
  exercised by the backends' specs).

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

- Any change to public API, behavior, or a design decision (D1–D22) must update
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
- `.github/` workflows, scripts and templates, `.github/dependabot.yml`,
  `config/detekt/detekt.yml`
- `AGENTS.md`, this section, milestone/label administration

### Dependencies

**Patch updates** (Dependabot, `app/dependabot`) are automation, not external
contributions — the orchestrator merges them. The configuration
(`.github/dependabot.yml`) lets **patch** updates of the library's Gradle
dependencies through only; the docs repository also takes minor updates of
its pip toolchain. Before merging, check three things: the diff shows nothing
but version strings, the upstream release notes mention no behaviour change,
and CI is green. Anything else is not a plain patch — close it and file an
issue.

**Minor and major upgrades** (a Kotlin or Spring Boot line, a new major of
the docs theme) change what users get or how the build behaves: deliberate
tasks with an issue, a changelog reading, the docs in the same change, and
the heavy checks before release.

**Workflow actions are bumped by hand** — Dependabot is not used for
`github-actions`: for a SHA pin it proposed a commit that carries no release
tag (suspendo-dev/suspendo-docs#95, 2026-12-06). A pin is always the commit a
release tag points to, with the version in a trailing comment
(`@<sha> # v4.4.4`). Procedure: run the audit
(`node .github/scripts/action-pins.mjs .github/workflows/*.yml` — the nightly
run reports it), then for each pin that is behind resolve the newest release
of the same major line with
`git ls-remote https://github.com/<owner>/<repo> "refs/tags/vX.Y.Z^{}"`
(the `^{}` line is the commit; an annotated tag's own SHA is not a commit),
and update the pin and its comment in one reviewed pull request per
repository. A new major of an action is an upgrade task, not a bump.

### Release secrets

The release workflow (`.github/workflows/release.yml`, trigger: tags `v*`)
first runs the heavy checks against the tag — the release gate, about 30
minutes before anything is published — and then reads these repository
secrets and passes them to Gradle as `ORG_GRADLE_PROJECT_…`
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
  on. This includes `heavy.yml` and the mutation floors in the root build
  file: a tag cut before a floor fix re-runs the gate with the old numbers.
- The gate can block a release: a failed required entry (ubuntu/JDK 21 build
  or a mutation floor) means `publish` never starts. Fix the cause on main,
  move the tag (delete and re-cut it — nothing was published), and watch the
  new run; never publish around the gate by dispatching the job by hand.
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
- **Test the row the engine writes.** Contract cases that create every row
  through the adoption path (`claimNext`) never see what `markRunning`
  writes: #175 (a lease born expired) and #176 (orphaned rows adopted)
  passed 820 green tests that way.
- **A body that returned must end in a journalable verdict.** A `FAILED`
  row is re-executed on replay (D5), so "journal a failure" never stops a
  re-execution loop (#173).
- **Every hosted loop must survive a failing iteration.** A loop without
  failure isolation stops on the first poison item while health stays UP
  (#174).
- **Coverage is not behaviour.** 96% line coverage coexisted with three
  reproduced critical defects; test strength under mutation (0.8.0
  baseline: core 65%, ktor 43%) is the measure that exposed them.
- **Doubles drift.** `suspendo-core/src/test` keeps a private in-memory
  journal with no run headers and no leases; when a real-backend bug is
  fixed, ask which double let it pass.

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

## Current state (2026-12-20 — M18, M19, and M20 done on `main`, all unreleased; the 0.12.0 train is the next decision)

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
- **M11 — queue controls: DONE, released in 0.8.0**
  (milestone #11 closed). D22 design (#166, docs PR #88 — GO on the three
  D18 deferrals as opt-in knobs judged by the backend clock; the in-memory
  token bucket explicitly rejected for rate limiting), engine (#167, PR
  #168 — `priority: Int = 0` producer knob with the claim order prepending
  `priority DESC` (all-`0` rows byte-identical to the settled contract;
  survives retry and requeue), `maxLaunchesPerSecond` on `QueueSpec` as a
  trailing-window `claimed_at` gate inside the per-queue advisory lock,
  `maxDepth` as atomic count-then-insert under the same lock, V10 migration
  + claim-index swap, `EnqueueResult.Refused` with the stated source break
  (`itemId`/`workflowId` moved onto `Accepted`/`Duplicate`),
  `QueueItemRefusedException`, `AbstractQueueControlsContract` with the
  8-thread boundary race on real Postgres; 801 tests green), guide (docs PR
  #89 — the "Queue controls" section in `queues.md`), example (#169,
  examples PR #21 — the queue-worker demo live-verified: priority jump,
  bounded-depth refusal over HTTP, rate throttle with ~1.2s spacing).
  Naming trivia removed from the docs site (#87 — the landscape naming
  table and the roadmap M0 checkbox were project history, not docs).
- **0.8.0 release train: DONE** (2026-12-05). Release PR #170 (CHANGELOG
  with the whole milestone + the stated source break, version, README),
  tag `v0.8.0` on 1d0fcef, release run **green on the first attempt**
  (third clean train in a row), repo1 verified **9/9 artifacts** (POM +
  jar + `.asc`), [GitHub
  Release](https://github.com/suspendo-dev/suspendo/releases/tag/v0.8.0) as
  Latest, docs sweep #91 (coordinates, V10 added to the getting-started
  migration list, M11 header → released), examples pin flip #22
  (`queue-worker` from Maven-Local `0.8.0-SNAPSHOT` to released
  coordinates — keeping the promise #21's README made; `events-pipeline`
  0.7.0 → 0.8.0), next-cycle PR #171 (`0.9.0-SNAPSHOT` + fresh
  `Unreleased`).
- **M12 — 0.8.1 correctness fixes: DONE, released in 0.8.1** (milestone #12
  closed, 10/10). Ten defects reproduced in the 2026-12-06 quality audit,
  each fixed with a failing-first regression test on every backend it
  touches: payload round-trip on every Postgres payload column (#173/#191 —
  PRs #189/#194, the lossless raw wrapper + transaction-level retry, D13
  amendment), poll-loop scan isolation (#174, PR #190 — the shared
  `launchScanLoop`), SQLite lease expiry (#175, PR #192), the SQLite
  terminal-run claim anti-join (#176, PR #195 — the #60 twin), `fail` never
  overwriting COMPLETED (#177, PR #193), backfill executing every claimed
  tick (#178, PR #197), the heartbeat surviving a failed renewal (#179, PR
  #200), a yielded adoption being a sleeping run (#180, PR #211), the
  `workers` docs truth (#181, PR #198), and the retention events series
  (#222, PR #229). Every fix carried its docs in the same change.
- **M13 — honest pipeline & test strength: DONE** (milestone #13 closed).
  Docs pipeline: PR build gate + nightly + per-ref concurrency + API
  reference from the latest release tag (PRs #92/#96/#100), required `build`
  check on docs main. Library: heavy checks nightly + release gate (#196 —
  JDK/OS matrix, per-module PIT timeouts and floors, flake repeater,
  action-pin audit; the gate blocks `publish`), mutation floors measured and
  re-measured with recorded reasoning (starter 62 via #207/#208 — 6 real
  gaps killed, equivalents argued; postgres 63 → 65 via #225/#228/#233 — the
  broken 5 s timeout fixed, ~315 survivors classified: 20 robust kills, the
  rest argued), coverage floor skips skeleton runs (#213, PR #224), the
  Docker-less Postgres build demands Docker in CI (#187/#206, PR #212),
  `Suspendo.VERSION` generated from the build (#209, PR #221), worker
  journal subclasses honoured (#205, PR #220), JDK 25 entry excludes detekt
  (PR #231 — the in-process invoker cannot leave the daemon JVM), detektTest
  wired for postgres (PR #226). Examples: the CI builds every example
  against its pin AND against library main (examples #23 — it caught two
  real drifts on day one), required `ci-ok`, nightly. Dependabot: patch-only
  for the library's Gradle dependencies; actions bumped BY HAND from release
  tags (Dependabot's first SHA-pin proposal was an untagged commit — docs
  #95 closed, the audit script `.github/scripts/action-pins.mjs` runs
  nightly).
- **0.8.1 release train: DONE** (2026-12-06). Release PR #232 (CHANGELOG —
  the correctness release, version 0.8.1), tag `v0.8.1` on fd27857, gated
  release run green (heavy gate first — the confirmation run 47691168224
  proved all floors honestly pass before the tag was cut), repo1 verified
  **9/9 artifacts**, [GitHub
  Release](https://github.com/suspendo-dev/suspendo/releases/tag/v0.8.1)
  published, examples pin flip examples #32 (`events-pipeline` +
  `queue-worker` → 0.8.1), docs sweep docs #104 (coordinates across five
  pages; historical shipped-in mentions kept), next-cycle PR #234
  (`0.9.0-SNAPSHOT` + fresh `Unreleased`).
- **M14 — queue lifecycle & durable-wait ergonomics: DONE** (milestone #14
  closed, 6/6), all on `main` unreleased (ships in the next train). Decided
  in-thread, then implemented through the PR gate: **the queue terminal
  contract** (#216, PR #240 — the poller owns the run verdict at its
  invocation boundary: `markWorkflowCompleted`/`markWorkflowFailed` outside
  any journaled access, so every finished queue run is retention-prunable;
  a yielded handler **parks** its item via `QueueJournal.parkItem` on the
  separate `QueueSpec.yieldRetryDelay` cadence — slot freed, no attempt
  increment, no `maxFailures`; `retry` requeues the derived originating
  item), **stale-writer fencing** (#223, PR #241 — a monotone `fence` on the
  run header, V11 migration + SQLite in-place, bumped by every admin write,
  anchored at an invocation's first touch, every journaled step write
  re-checked, typed `WorkflowFenceChangedException`; `touchWorkflowHeader`
  widened to `WorkflowHeaderTouch?` — a Journal-interface source break to
  call out in the 0.9.0 release summary), the **fresh-path claim hole**
  (#242, PR #244 — the expired-lease adoption arm anti-joins terminal
  headers; the pending arm deliberately unguarded: a capped-retry item is
  PENDING under a FAILED header legitimately), the **kill-park residual**
  (#245, PR #248 — the kill dead-letters the derived parked item inside its
  transaction; `retry` re-admits the DEAD item), the **six surviving medium
  findings** from the 2026-12-06 audit (#243, PR #246 — queue verdict
  guards, schedule verdict classification, SQLite provisioning atomicity,
  inner-`withTimeout` classification with the audit's direction corrected
  by probe evidence, `enqueueAndAwait` validation order, rerunnable V6/V7/
  V10; two findings closed as no-longer-reproducing with EXPLAIN/migration
  evidence), and the docs-truth trio (#230/#238/#229). The nightly heavies
  stayed green through every merge (JDK 25 green since #231's excludes).
- **0.9.0 release train: DONE** (2026-12-13). Release PR #251 (CHANGELOG —
  the M14 queue-lifecycle release with the stated `touchWorkflowHeader`
  source break, version 0.9.0), tag `v0.9.0` on 1cb5e54, gated release run
  49139890272 green **17/17 on the first attempt**, [GitHub
  Release](https://github.com/suspendo-dev/suspendo/releases/tag/v0.9.0)
  published, **9 artifacts, MIT**, next-cycle PR #256 (`0.10.0-SNAPSHOT`
  + fresh `Unreleased`). The docs site took its biggest overhaul of the
  project the same week (merged docs PRs #110–#115 and #117–#118: 0.9.0
  coordinates, the V1–V11 migration inventory, SQLite's nine-table truth,
  a new detekt guide, the grouped sidebar navigation, roadmap M12–M14,
  the side-effects quick-usage section, the 0.9.0 announcement refresh,
  the D23 note, and D23's post-probe corrections), the examples flipped
  to 0.9.0 with the README accuracy fixes (examples #41), and the
  library READMEs were corrected against source (#257).
- **0.10.0 release train: DONE** (2026-12-15). Release PR #265 (CHANGELOG +
  version + the README pitch given its type arguments, compile-probed
  byte-for-byte against the built artifacts), tag `v0.10.0` on 7e9f94d,
  gated release run 49597020656 green (publish job BUILD SUCCESSFUL),
  repo1 verified **9/9** HTTP 200, [GitHub
  Release](https://github.com/suspendo-dev/suspendo/releases/tag/v0.10.0)
  published, next-cycle PR (this change: `0.11.0-SNAPSHOT` + fresh
  `Unreleased`). The D23 sweep landed with the train: docs
  ([suspendo-docs#119](https://github.com/suspendo-dev/suspendo-docs/pull/119)
  +
  [suspendo-docs#120](https://github.com/suspendo-dev/suspendo-docs/pull/120)
  — kotlin.time literals, the typed-step guide section, the
  getting-started modernization, the typed landing pitch, the 0.10.0
  announcement refresh, the roadmap truth-fix) and examples (examples #46
  — all seven pins flipped with the six apps' step payloads migrated to
  typed steps, 7/7 local suites green, step names preserved; merged at
  examples `74d5549` with all 15 checks green).
- **0.11.0 release train: DONE** (2026-12-17). Release PR #276 (CHANGELOG
  headline + V12 upgrade note + README coordinates), tag `v0.11.0` on
  `136f457`, gated release run 50055795258 green (publish job BUILD
  SUCCESSFUL), repo1 verified **9/9** HTTP 200, [GitHub
  Release](https://github.com/suspendo-dev/suspendo/releases/tag/v0.11.0)
  published, next-cycle PR (this change: `0.12.0-SNAPSHOT` + fresh
  `Unreleased`).
- **M15 — public API consistency (D23): DONE** (milestone #15 closed
  4/4; all unreleased — ships in the 0.10.0 train). Designed by D23
  ([suspendo-docs#114](https://github.com/suspendo-dev/suspendo-docs/pull/114),
  verified with Kotlin 2.4.21 compiler probes for overload resolution,
  binary compatibility, and the infinite-duration saturation) and run as
  four slices: the additive `kotlin.time.Duration` twins for public
  functions and default-bodied capability members (#252, PR #260 + docs
  #117 — 483 lines, accepted over the ~400 target for API cohesion), the
  secondary-constructor twins plus the folded `QueueJournal.claimNextItem`
  twin (#253, PRs #261 + #262 — split under the sizing rule; core covers
  `QueueSpec`/pollers/`BackfillBounds`/`FireOnceLatest`, the non-core
  modules carry their own private finite-duration check), the typed
  `WorkflowContext.step<T>()` overloads with the shared D7 null-payload
  decode rule (#254, PR #259), and the Micrometer capability-exception
  alignment to `UnsupportedOperationException` (#255, PR #258 + docs
  #116 — the one 0.x behavior change, recorded in `Unreleased`).
  D23 was corrected post-implementation
  ([suspendo-docs#118](https://github.com/suspendo-dev/suspendo-docs/pull/118)):
  the saturated conversion fails on JDK 21 with `ArithmeticException:
  long overflow`, not `DateTimeException`, and the "shared" helper
  splits per module under Kotlin's `internal` visibility. Coverage held
  (core 0.8082 after #261); every slice kept the raw `java.time` shapes
  and every existing call site binding unchanged.
- **M16 — workflow versioning guardrails (D10 v2): DONE** (milestone #16
  closed 4/4; all unreleased — ships in the 0.11.0 train, `V12` included).
  Designed by D10 v2
  ([suspendo-docs#121](https://github.com/suspendo-dev/suspendo-docs/pull/121)
  — the Option (b)-lite half of the D10 proposal decided GO; version
  routing explicitly rejected for 0.x) and run as four slices: the
  per-step schema hash recorded on every completion (#267, PR #271 —
  913 lines accepted over the ~400 target: a cross-module migration
  slice — core hasher + Postgres `V12__add_step_schema_hash.sql` +
  SQLite in-place + testkit + the three-backend contract; the hash is of
  the decoded shape so D13-wrapped payloads hash identically; pre-V12
  rows stay NULL and never mismatch), the replay compatibility check
  under `SchemaMismatchPolicy` (#268, PR #272 — `WARN_AND_CONTINUE`
  default / `FAIL_FAST` with the typed `StepSchemaMismatchException` /
  `IGNORE`; compare-before-decode on the shared lookup branch,
  NULL-on-either-side never mismatches; the `schemaMismatchPolicy` +
  `onSchemaMismatch` knobs on `Suspendo.workflow`), the ops surface
  (#269, PR #273 — the `suspendo.step.schema.mismatch` counter,
  incrementing under WARN only, fed through `onSchemaMismatch` per the
  `incrementPruned` precedent; the Ktor `workflow { }` block and the
  Boot `suspendo.schema-mismatch-policy` property), and the docs sweep
  (#270, [suspendo-docs#122](https://github.com/suspendo-dev/suspendo-docs/pull/122)
  + PR #274 — the versioning page collapsed from proposal to shipped
  contract, V12 across the migration inventories, the counter and knobs
  documented). The weekly Dependabot batch rode along the way
  (#263 dokka/wrapper, examples #42–#45). Both engine slices kept the
  raw `step` signature untouched and default behavior unchanged for
  existing users.
- **M17 — read-only query API and update-with-start (D24): DONE**
  (milestone #17 closed 4/4; all unreleased — ships in the 0.12.0 train).
  Designed by D24
  ([suspendo-docs#123](https://github.com/suspendo-dev/suspendo-docs/pull/123)
  — both D19 deferrals decided GO; no other write API, no ad-hoc step
  surgery, no cross-run search) and run as four slices: the `RunQuery`
  read capability (#277, PR #281 — `Suspendo.queryRun`'s typed per-run
  snapshot plus `Suspendo.readStepResult<T>` under the D23 codec rules;
  read-only PROVEN in the contract — the fence and row counts come back
  identical across a query, so dashboard polls never reset the retention
  clock; no migration, PK-prefix reads only), the Ktor snapshot admin
  route (#278, PR #283 — `GET {basePath}/runs/{workflowId}/snapshot`,
  200/404/501 with the optional-capability table), `sendUpdateWithStart`
  (#279, PR #282 — start-or-buffer-or-reject over the `UpdateJournal`:
  one transaction claims the header by insert and parks the `PENDING`
  update; `Started` runs the carried body in the caller's process whose
  first `awaitUpdate` consumes it; terminal rejection stays the D17
  check verbatim and reopen stays `AdminWriteOps.retry`; the start race
  pinned on real Postgres), and the docs sweep (#270's pattern, #280,
  [suspendo-docs#122](https://github.com/suspendo-dev/suspendo-docs/pull/122)'s
  successor [suspendo-docs#124](https://github.com/suspendo-dev/suspendo-docs/pull/124)
  — a new run-query page, the Update-with-start contract, the route
  table, M17 truth — plus PR #284 for the library README). Read the
  testkit's lock-order comment before touching `InMemoryJournal`'s
  send path: the update insert deliberately runs under the store lock
  because its terminal callback re-enters `scheduleLock` from inside.
- **M18 — web console (D25): DONE** (milestone #18 closed 8/8; all
  unreleased — ships in the 0.12.0 train as the 10th artifact). Designed by
  D25 ([suspendo-docs#125](https://github.com/suspendo-dev/suspendo-docs/pull/125))
  and run as seven code slices plus the docs sweep: the module skeleton
  (#297, PR #315 — the `SuspendoConsole` plugin, `ConsoleConfig`, the
  capability-aware page registry, the layout), the runs list and run detail
  pages (#298, PR #318), the queues page (#300, PR #316), the schedules page
  (#301, PR #317), run actions plus the opt-in typed result peek (#299, PR
  #320), the side-effect resolution page (#302, PR #319), the retention and
  metrics summary pages (#303, PR #321), and the docs sweep (#304,
  [suspendo-docs#130](https://github.com/suspendo-dev/suspendo-docs/pull/130)
  + PR #326). Every slice ran over the ~400-line target (443–894 changed
  lines), each accepted with its reasoning in the PR. Corrected after the
  merge: slice 7 linked the `suspendo.sideeffects.unknown` gauge as a meter
  the journal cannot reconstruct — it is a journal count, which D25 surface
  (9) says the summary shows (#325, PR #327) — and the design note now
  carries a "D25 as shipped" paragraph
  ([suspendo-docs#131](https://github.com/suspendo-dev/suspendo-docs/pull/131)).
- **M19 — operator parity & observability: DONE** (milestone #19 closed
  6/6; all unreleased — ships in the 0.12.0 train): the filtered,
  backend-paged run listing with SQLite implementing `RunListing` (#287, PR
  #307), the `suspendo.step.duration` histogram (#288, PR #309), the
  `isOutcomeKnownFailed` side-effect predicate (#290, PR #305), queue
  pause/resume with the rerunnable `V13` migration (#291, PR #306), the
  Boot starter's read-only admin endpoints (#293, PR #310) and admin write
  endpoints (#294, PR #314). The per-PR gates stayed green throughout and
  missed what the nightly caught: the starter's test strength fell to 59
  against its 62 floor (#323, two bullets down).
- **M20 — expressiveness & quality: DONE** (milestone #20 closed 4/4;
  all unreleased — ships in the 0.12.0 train): the schedule admin delete and
  backfill routes (#292, PR #312), the `BlockingCallInWorkflow` (#295, PR
  #311) and `PrintlnInWorkflow` (#296, PR #313) detekt rules, and the
  announcement draft refreshed to 0.12.0 (#289,
  [suspendo-docs#129](https://github.com/suspendo-dev/suspendo-docs/pull/129),
  still draft-only).
- **The red nightly and its fix (#323): DONE.** The heavy gate — the
  release gate — was red on 2026-12-19 and 2026-12-20 in one job,
  `mutation (suspendo-spring-boot-starter)`: test strength 59 against the
  62 floor, because the M19 admin endpoints added ~274 mutants that line
  coverage passed and the specs half killed. Three test-only PRs (#329,
  #330, #331 — the routes' JSON bodies field by field, every outcome arm
  including the 501s, the parameter parsers' boundary branches, and one
  test served through the autoconfigured router) brought the module to 70 %
  (207 of 323 killed; re-measured on `main` by the orchestrator, identical
  to the agent's number), and #332 raised the floor to 65 (= 70 − 5) with
  the surviving 88 mutants classified as equivalence families. No
  production code changed and no real defect was found.
- **Post-wave fixes, same day: DONE.** The #324 docs sweep, comparing the Ktor and
  Boot admin surfaces, surfaced a real reporting gap: the Ktor retention prune
  route's JSON dropped `eventsDeleted` — `RetentionPruneDto` predates the D21
  events table and was never widened, so every release since 0.7.0 under-reported
  what a prune deletes (#333, PR #335, fixed failing-first). And while adding that
  fix's changelog entry, a structural check found a duplicated empty `## 0.11.0`
  heading in `CHANGELOG.md` — residue of the #286 next-cycle resolution, invisible
  to the marker and entry counts #322 checked; removed with the file re-verified
  byte-identical to the `v0.11.0` tag below `Unreleased` (#334).
- Lessons from this wave, for the next one. (1) A squash merge can land
  conflict markers on `main`: the #317 squash broke `CHANGELOG.md` for two
  days and only the hotfix #322 repaired it — after every merge that touches
  the changelog, read the file on `main`; a CI check for markers is a
  recorded candidate. (2) The per-PR gates (tests, detekt, line coverage)
  say nothing about test strength: a module that gains a feature set needs
  a mutation measurement before a train, not a red nightly to reveal it.
  (3) A slice can deviate from its design note with a plausible
  justification (#325): compare each slice against its note when the docs
  sweep is written, and record the deviations in the note. (4) Parallel
  slices on one registry (`defaultConsolePages`, `ConsoleContext`) conflict
  on rebase; the resolution is additive — keep every side, then verify the
  built tree rather than a pushed head. (5) A docs deferral needs a filed issue: #309 said "the docs-site
  section is the M19 docs sweep, not part of this change", but no such sweep issue
  existed (M17 filed one), and three shipped surfaces went undocumented until #324.
  (6) After any changelog conflict, diff the release sections against the last
  release tag — heading structure, not just marker and entry counts (#334).
- Infra: CI on every PR (Kotest + strict detekt + JaCoCo per-module floor
  0.80), release workflow on `v*` tags (publishAndReleaseToMavenCentral with
  ORG_GRADLE_PROJECT_mavenCentralUsername/Password + signingInMemoryKey/
  Password/Id secrets — the key id secret is the 8-hex form C1D39519),
  branch protection: PR + green `build` check +
  CODEOWNERS owner review for EXTERNAL PRs (never bypassed); internal PRs
  merge via --admin on green CI per the merge policy, PR template with
  mandatory verification section, worktree protocol for ALL repos
  (library + docs + examples), plain-text `Closes #N` in PR bodies.
- Entry point for a new session: **M1–M20 are CLOSED**; **0.11.0** is the
  current Maven Central release (**9 artifacts**, MIT); `main` is at
  `0.12.0-SNAPSHOT` carrying the unreleased M17 read surface, the M18 web
  console, the M19 operator-parity set, and the M20 quality items — the
  **0.12.0 train** ships them (same playbook with two changes: it publishes
  **10 artifacts** — `suspendo-console` is new, so the repo1 poll and the
  release notes go 10/10, and its publishing was pre-flighted locally:
  POM, sources jar, and Dokka javadoc jar all build; and its release gate
  is `heavy.yml` — green on `main` since the 2026-12-20 dispatch (run
  50669453258, dispatched after the #332 floor fix: all 16 jobs green — the
  three OS/JDK builds, all eight mutation jobs at their floors, the three
  flake repeaters, the action-pin audit; the only `main` commits after it
  are the #335 test-and-changelog fix and docs). No
  named feature candidate is left: the next
  wave needs a design pass first. Recorded candidates, none to be started
  without one: a mutation target and a nightly matrix entry for
  `suspendo-console` (it has none — measure first, then set the floor);
  console forms for queue pause/resume, schedule delete, and the `paused`
  flag (operator surfaces that shipped after D25 was decided); and a CI
  check that fails on conflict markers in tracked files. Announcement
  publish stays the owner's call — the draft is refreshed to 0.12.0
  ([suspendo-docs#129](https://github.com/suspendo-dev/suspendo-docs/pull/129))
  and still draft-only. Release mechanics are stable: same playbook as
  0.5.0–0.11.0.
- **License: MIT** (relicensed from Apache-2.0 by the sole copyright holder;
  versions 0.1.0–0.3.0 remain Apache-2.0 on Maven Central — POMs immutable).
  LICENSE files exist in all three repositories.
- If this section is stale — it is your first task to fix it.
