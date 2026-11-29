# AGENTS.md — working conventions for Suspendo

This file is the operating manual for anyone (human or agent) working on this
repository. Read it before your first change.

## What this project is

**Suspendo** — an embedded, coroutine-native durable execution library for
Kotlin. Long-running work is split into `suspend` steps; every completed step
is journaled; after a crash the workflow resumes from exactly where it
stopped — completed steps are skipped, not re-run.

Positioning: **coroutine-native, embedded (Postgres), Ktor-first**. The
one-line pitch: *suspend a step, survive a crash.*

## Where things live

| Artifact | Location |
|---|---|
| Code (this repo) | Gradle multi-module: `suspendo-core`, `suspendo-postgres`, `suspendo-ktor`, `suspendo-test` |
| Documentation site | repo [suspendo-dev/suspendo-docs](https://github.com/suspendo-dev/suspendo-docs) → https://suspendo-dev.github.io/suspendo-docs/ |
| Landscape review / design notes / roadmap | docs site, sections *Landscape*, *Design notes*, *Roadmap* |
| Task slicing | GitHub issues in this repo, milestone **M1 — minimal durable core** |

Design decisions are numbered (D1–D6) in the docs-site *Design notes*. When a
decision changes or is made, update the design notes in the same change —
stale design docs are treated as a bug.

## Build & verify

```bash
./gradlew build              # compile + Kotest tests + detekt (strict)
./gradlew :suspendo-core:test  # one module's tests only
```

The build must stay **green** before every push: detekt is configured with
`maxIssues: 0` and `warningsAsErrors: true` — any finding fails the build.
Config changes (`config/detekt/detekt.yml`) require an issue first.

Note for fresh clones: run `gradle wrapper` once with any local Gradle to
generate `./gradlew` if it is missing.

## Code conventions

- **Language**: all code, comments, KDoc, issues, PRs, commit messages —
  English. (Russian is used in private coordination repos, never here.)
- Packages: `dev.suspendo.<module>`.
- Public API: explicit visibility modifiers, KDoc on every public symbol,
  `@JvmInline value class` for identifier types.
- Tests: **Kotest** (`FunSpec`), one spec per behavior/protocol, no JUnit-style
  assertion libraries in production tests.
- Exceptions in library code carry messages; no swallowed exceptions; no
  `TODO()` without a linked GitHub issue.

## Commits

- Imperative subject line, one logical change per commit.
- Reference issues in the body or subject (`#12`); closing a task: `Fixes #12`.
- This is our own project (no DCO requirement); commit identity:
  `Inf1um <vadimlazuk5@gmail.com>`.

## Task workflow (for agent sessions)

1. Pick an open issue from the **M1** milestone (or the tracking issue).
2. Re-read the linked design-notes section; if the issue contradicts it, stop
   and raise it in the issue thread.
3. Implement with tests first where practical; keep `./gradlew build` green.
4. Push, open a PR (or push to `main` for small, verified changes — prefer PRs
   once more than one session works in parallel).
5. Close the issue in the commit message; update the tracking issue checkboxes.

## Current state (2026-11-29)

- M1 started: journal protocol types (`Journal`, `StepRef`, `StepOutcome`),
  `InMemoryJournal`, Kotest protocol spec — green.
- Next in M1: step engine, payload codec decision, retries, durable sleep,
  Postgres journal, lease recovery, Ktor plugin, testkit, example app.
