# suspendo-postgres

`dev.suspendo.postgres.PostgresJournal` — the Postgres implementation of the
Suspendo step journal (`dev.suspendo.core.Journal`, design notes D3) over
plain JDBC. No ORM.

## Schema

Apply `src/main/resources/db/V1__create_step_journal.sql` to your database
before use — the module ships it as a classpath resource and never
auto-migrates. The table is `suspendo_step_journal`, keyed by
`(workflow_id, step_name)` (primary key, i.e. the issue's UNIQUE constraint).

Two columns extend the M1 draft schema (documented adjustment): a
`COMPLETED` outcome carries its serialized result in `payload` (jsonb,
nullable), while a `FAILED` outcome stores its detail in `error_message`
(text) and `retryable` (boolean) — failure messages are not JSON, so they do
not fit the payload column.

Clock contract: the journal never touches the application clock — every
`updated_at` is written by Postgres via `now()`. Later lease and timer
queries (design notes D4/D5) can therefore compare database time only.

## Wiring

Pass any pooled `javax.sql.DataSource`:

```kotlin
val journal = PostgresJournal(dataSource)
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
- `fail` upserts unconditionally (a failure replaces whatever was recorded,
  clearing any result payload) — matching `InMemoryJournal`.
- Payloads are `jsonb`: they must be valid JSON; Postgres normalizes their
  formatting, content is preserved, and round-trips are byte-stable when the
  payload is written in jsonb-canonical form.

## Tests

- Unit tests (`JournalRowMappingSpec`) run everywhere, no database needed.
- Integration tests (`PostgresJournalProtocolSpec`,
  `PostgresJournalRowSemanticsSpec`, `PostgresJournalConcurrencySpec`) start a
  real Postgres 18 via Testcontainers and therefore **require a running
  Docker daemon**. Without Docker they register no tests and the build stays
  green; CI (ubuntu runners with Docker) always executes them.
