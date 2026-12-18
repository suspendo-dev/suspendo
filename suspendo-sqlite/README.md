# suspendo-sqlite

`dev.suspendo.sqlite.SqliteJournal` — the SQLite implementation of the Suspendo
step journal (`dev.suspendo.core.Journal`, design notes D3): durable timers
(D4), step leases with claim/renew (D5), and the optional `StepStatusCounts`
(issue #20) and `RunListing` (issue #26, with the #287 `since`/`limit`
filters) capabilities. The "try Suspendo without a server" backend — one
dependency, one file, no Docker, no migrations to run.

## Schema

`SqliteJournal` applies `src/main/resources/db/V1__create_sqlite_journal.sql`
once at construction (`ensureSqliteSchema`). Every statement is
`CREATE ... IF NOT EXISTS`, so construction is idempotent. On an existing
database the same pass first runs in-place upgrade checks (`PRAGMA
table_info` + `ALTER TABLE ADD COLUMN`) that add any column a file created by
an older library version is missing — the failure-policy, queue-controls,
update-replies, run-fence and schema-hash columns (see below). This is a deliberate
divergence from `PostgresJournal`, which ships its DDL and never
auto-migrates: an embedded database is provisioned by design — zero setup is
the point of this backend.

Nine tables, all created by that one file — it ships the schema at the final
shape the Postgres migration chain reaches after V12 (its V6, V7, V8, V10,
V11 and V12 add columns and indexes, never tables), and the Postgres migration
that introduced each table is noted in parentheses: `suspendo_step_journal` (V1)
keyed by `(workflow_id, step_name)`, `suspendo_timer_journal` (V1) keyed by
`(workflow_id, timer_name)`, `suspendo_side_effect_journal` (V2) keyed by
`(workflow_id, step_name)` for write-ahead side-effect intents
(`SideEffectJournal`, design notes D12), `suspendo_workflows` (V1) for
workflow run headers, `suspendo_schedules` (V3) for scheduled workflows
(`ScheduleJournal`, design notes D16), `suspendo_signals` (V4) and
`suspendo_signal_waits` (V4) for durable external signals (`SignalJournal`,
design notes D17), `suspendo_queue_items` (V5) for the queue journal
(`QueueJournal`, design notes D18) — carrying the failure-policy `attempts`
column and the D22 queue controls: enqueue-time priority (`priority`), the
dispatch-rate limit (`claimed_at`) and bounded-depth enqueue rejection — and
`suspendo_workflow_events` (V9) for outbound events (`EventJournal`, design
notes D21).

Journal files created before the admin fence (issue #223 — a killed run stays
dead) are upgraded in place on open, the same `PRAGMA table_info` +
`ALTER TABLE ADD COLUMN` mechanism that added the D22 queue-controls columns:
`suspendo_workflows` gains `fence INTEGER NOT NULL DEFAULT 0`, every existing
row lands at 0, and fencing begins at the first admin write after the
upgrade (SQLite runs none — no `AdminWriteOps` capability — so the guarded
access always compares equal here). The same pass adds the step journal's
nullable `schema_hash` column (design notes D10 v2, issue #267): the engine
records the SHA-256 fingerprint of each step's decoded shape with every new
completion, while pre-upgrade rows keep NULL.

Storage notes (SQLite has no native types for these):

- timestamps are INTEGER epoch milliseconds;
- booleans are INTEGER 0/1/NULL;
- payloads are stored verbatim as TEXT — no JSON validation. The Postgres
  `jsonb` backend is the enforcing one; the engine's codec already emits JSON.

## Clock contract (divergence from PostgresJournal)

SQLite is embedded — there is no separate database clock to own time. The
journal takes a `dev.suspendo.core.Clock` (`Clock.system` by default) and
writes and judges every `updated_at`, `lease_until` and timer deadline against
it. Tests inject a virtual clock (`VirtualClock` from suspendo-test) and
simulate lease expiry by moving the clock — never by sleeping. In production
the injected system clock is the host's clock, which for a single host is the
only time that matters; do not expect clocks of different hosts to agree if
you ignore the deployment limits below.

## Wiring

```kotlin
val journal = SqliteJournal("jdbc:sqlite:/var/lib/app/suspendo.db")

// claims (WorkerId.random() by default, leaseDuration 30s by default)
val claimed = journal.claimNext()
if (claimed != null) {
    // replay the run: completed steps are skipped by the journal rules (D2);
    // step bodies return String? payloads (null = no payload)
    Suspendo.workflow(claimed.workflowId, journal) {
        step("charge") { /* idempotent work */ "charged" }
    }
    // long-running bodies renew on a heartbeat:
    // journal.renewLease(claimed.ref) / journal.renewWorkflowLease(claimed.workflowId)
}
```

The journal is a `suspend`-function API over plain JDBC; every call runs
inside `withContext(Dispatchers.IO)`. This module ships the journal and the
claim/renew primitives (the `PostgresWorker` polling-loop pattern is
host-side here — drive `claimNext` from your own loop until a SQLite worker
module exists).

## Concurrency model — read before scaling out

SQLite has no `FOR UPDATE SKIP LOCKED`. This backend's strategy is
**`BEGIN IMMEDIATE`-serialized writers**:

- Every write runs in a transaction that begins with `BEGIN IMMEDIATE` — the
  SQLite write lock is acquired up front, so a claim's scan-then-lease pair
  cannot interleave with another writer. Whichever journal instance grabs the
  lock first claims the row; contenders wait on the write lock
  (`busy_timeout`, 5 s by default) and then read the freshly committed lease.
  This is the analogue of `PostgresJournal.claimNext`'s `SKIP LOCKED`:
  exactly one claim per due row. `SqliteJournalConcurrencySpec` proves it by
  racing two journal instances (two connections, the multi-process analogue)
  on one file.
- Reads (`lookup`, `pollDueTimers`, `statusCounts`) run outside the write
  lock, and WAL journaling (file databases) keeps readers and the single
  writer from blocking each other. In-memory databases ignore WAL (they have
  no journal file) — they are single-connection by construction.
- One `SqliteJournal` instance owns exactly one SQLite connection, and all of
  its operations serialize through a coroutine mutex: a journal is safe to
  share across coroutines, and one instance is never a source of contention
  against itself. Cross-instance ordering is SQLite's file lock.

Supported deployments, honestly:

- **Single JVM process, any number of worker coroutines** — the intended
  model. Everything serializes through SQLite's single-writer lock; claim
  correctness is identical to the Postgres backend.
- **A few processes on one host sharing one database file** — works: WAL plus
  file locks plus `busy_timeout` serialize writers, claims stay correct. The
  cost is queuing: every writer waits behind every other, so the throughput
  ceiling is SQLite's write lock, not your CPU count.
- **Multi-host, or the same file over a network filesystem (NFS/SMB)** — not
  supported. SQLite's file locking is unreliable on network filesystems and
  this module makes no attempt to work around that. Use `PostgresJournal`
  (its `SKIP LOCKED` claims are built for exactly this).

Lease semantics match D5: expiry is judged by the injected clock, an expired
lease is adoptable by any claimant, and crash-safe replay relies on steps
being idempotent — same as every backend.

Queues (issue #216) carry the same terminal contract as the Postgres backend,
serialized through the same `BEGIN IMMEDIATE` writer lock: `QueuePoller`
finalizes the run-header verdict after the item verdict (never on a yield), a
handler ending in a durable wait parks its item PENDING (`parkItem`, no
attempt increment, no concurrency slot) until the wait resolves and the
replay closes item and header together, and every finished queue run is
prunable by the injected-clock retention cutoff.

## Tests

- The shared contract specs (`AbstractJournalContract`,
  `AbstractTimerJournalContract`, `AbstractStepStatusCountsContract`,
  `AbstractRunListingContract` from suspendo-test) run on in-memory SQLite —
  one fresh `:memory:` database per case, so the counts and run-listing
  contracts need no truncation.
- Claim/lease semantics (`SqliteJournalClaimSpec`) run on a file-backed
  database with a `VirtualClock` — expiry is simulated by moving the clock.
- `SqliteJournalConcurrencySpec` races two instances on one file — the
  proof that `BEGIN IMMEDIATE` serialization holds across connections.
- No Docker, no real sleeps: everything runs in a plain `./gradlew build`.
