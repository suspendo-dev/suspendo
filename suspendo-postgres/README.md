# suspendo-postgres

`dev.suspendo.postgres.PostgresJournal` — the Postgres implementation of the
Suspendo step journal (`dev.suspendo.core.Journal`, design notes D3) over
plain JDBC. No ORM.

## Schema

Apply `src/main/resources/db/V1__create_step_journal.sql` to your database
before use — the module ships it as a classpath resource and never
auto-migrates. The table is `suspendo_step_journal`, keyed by
`(workflow_id, step_name)` (primary key, i.e. the issue's UNIQUE constraint).

For write-ahead side effects (`WorkflowContext.sideEffect`, design notes D12),
also apply `src/main/resources/db/V2__create_side_effect_journal.sql`
(`SIDE_EFFECT_JOURNAL_DDL_RESOURCE`). It adds `suspendo_side_effect_journal`,
keyed by `(workflow_id, step_name)` with `idempotency_key`, `status`
(`INTENT_RECORDED` / `COMPLETED` / `FAILED`), `payload` (`jsonb`),
`error_message`, `created_at` / `updated_at` (written by Postgres `now()`),
and a partial index `suspendo_side_effect_unknown` over `INTENT_RECORDED` rows
for operator discovery.

For scheduled workflows (`Suspendo.applySchedules` / `SchedulePoller`, design
notes D16), also apply `src/main/resources/db/V3__create_schedules.sql`
(`SCHEDULES_DDL_RESOURCE`). It adds `suspendo_schedules` with a partial index
`suspendo_schedules_due` over `ACTIVE` rows; `claimDueSchedule` claims one due
row atomically via `FOR UPDATE SKIP LOCKED` gated by Postgres `now()`.

For external signals (`WorkflowContext.awaitSignal` / `awaitSignalOrNull`,
`Suspendo.sendSignal`, `SignalPoller`, design notes D17), also apply
`src/main/resources/db/V4__create_signals.sql` (`SIGNALS_DDL_RESOURCE`). It
adds `suspendo_signals` (with partial unique idempotency index and partial FIFO
`PENDING` index) and `suspendo_signal_waits` (with partial `WAITING` and
deadline indexes); consumption claims the earliest `PENDING` signal atomically
via `FOR UPDATE SKIP LOCKED` and gates wait deadlines by Postgres `now()`.

Two columns extend the M1 draft schema (documented adjustment): a
`COMPLETED` outcome carries its serialized result in `payload` (jsonb,
nullable), while a `FAILED` outcome stores its detail in `error_message`
(text) and `retryable` (boolean) — failure messages are not JSON, so they do
not fit the payload column.

Clock contract: the journal never touches the application clock — every
`updated_at` and `lease_until` is written by Postgres via `now()`. Lease
expiry and adoption (design notes D5) therefore compare database time only.

Lease columns (D5, extended in place in V1 pre-release): `leased_by` (text,
nullable) and `lease_until` (timestamptz, nullable) plus a partial index
`suspendo_step_journal_due` over non-COMPLETED rows.

## Wiring

Pass any pooled `javax.sql.DataSource` (optionally with a `WorkerId` and
`leaseDuration`):

```kotlin
val journal = PostgresJournal(dataSource, workerId = WorkerId("worker-1"))
val worker = PostgresWorker(journal) {
    val charge = step("charge") { /* idempotent work */ }
    step("notify") { /* idempotent work */ }
}
```

The module ships the JDBC driver (`org.postgresql:postgresql`) but no
connection pool — use HikariCP (as the integration tests do) or whatever pool
your host environment provides. Journal calls are `suspend` functions; JDBC
runs inside `withContext(Dispatchers.IO)` and each operation commits one
database transaction at the default READ COMMITTED level.

## Semantics

- `lookup` returns the recorded outcome; `null` while the step is RUNNING or
  unknown.
- `markRunning` records the attempt now in flight: inserts a RUNNING row
  (attempt 1), counts one more attempt on an already-RUNNING row (crash +
  replay), and returns a FAILED row to RUNNING with its failure cleared
  (failed is not terminal — the next attempt re-executes). A COMPLETED row is
  never touched: the recorded result of a completed step is terminal.
- `complete` runs one transaction: an `INSERT ... ON CONFLICT` upsert that
  transitions any non-COMPLETED row (absent, RUNNING, FAILED) to COMPLETED,
  followed by a read-back of the committed row in the same transaction. Two
  racing workers can never record different results — the loser's upsert
  branch is filtered out by the `WHERE status <> 'COMPLETED'` guard — and a
  duplicate completion never overwrites the recorded outcome.
- `fail` upserts absent, RUNNING, and FAILED rows (a failure replaces whatever
  was recorded, clearing any result payload) — matching `InMemoryJournal`. An
  existing COMPLETED row is terminal: a late failure from a stale worker is a
  no-op and the recorded result stands (issue #177).
- Payloads are `jsonb` in every user-payload column — step results, signal and
  update payloads, the wait claim's `resolved_payload` copy, event payloads,
  queue-item payloads, and side-effect results: a payload Postgres accepts is
  stored as JSON text (Postgres normalizes its formatting, content is
  preserved); anything Postgres rejects — not valid JSON, or text containing
  U+0000 — is stored losslessly as a base64 raw-payload wrapper and unwrapped
  on every read, so any `String?` round-trips through every column (issues
  #173/#191). The "stored as jsonb" comments in the applied migration files
  (`V2`, `V4`, `V5`, `V9`) are historical — Flyway verifies checksums of
  applied migrations, so the rule lives here instead of in those files.

- `claimNext` / `renewLease` / `renewWorkflowLease` and `PostgresWorker`:
  workers claim due or lease-expired non-COMPLETED rows with `FOR UPDATE SKIP
  LOCKED` (expiry judged by Postgres `now()`), replay the workflow via
  `Suspendo.workflow` (skipping COMPLETED steps, re-executing RUNNING/FAILED
  steps), and renew the lease on a bounded heartbeat while in flight.

## Tests

- Unit tests (`JournalRowMappingSpec`, `LeasePolicySpec`) run everywhere, no
  database needed.
- Integration tests (`PostgresJournalProtocolSpec`,
  `PostgresJournalTimerContractSpec`, `PostgresJournalTimerSpec`,
  `PostgresJournalRowSemanticsSpec`, `PostgresJournalConcurrencySpec`,
  `PostgresLeaseRecoverySpec`) start a real Postgres 18 via Testcontainers and
  therefore **require a running Docker daemon**. Without Docker they register
  no tests, the test task runs the two unit specs only (12 tests today), and
  the JaCoCo coverage floor skips such skeleton runs — so the build stays
  green with unit coverage; the floor is enforced where the real suite runs
  (CI, ubuntu runners with Docker, always executes them). Where the skip is
  not acceptable (CI, or a local check that the Postgres suite really ran),
  set `SUSPENDO_REQUIRE_DOCKER=true`: then a missing Docker daemon fails the
  build loudly instead of skipping silently.
