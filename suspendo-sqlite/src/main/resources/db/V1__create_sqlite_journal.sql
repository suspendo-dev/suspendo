-- Suspendo step + timer journal for SQLite (design notes D3/D4/D5).
-- SqliteJournal applies this file once at construction — every statement is
-- CREATE ... IF NOT EXISTS, so construction is idempotent and an embedded
-- database needs zero setup. The schema is shipped as a resource for
-- inspection (divergence from PostgresJournal documented in the README:
-- the Postgres backend never auto-migrates, this one does, by design).
--
-- Clock contract: SQLite is embedded and has no separate database clock.
-- Timestamps are INTEGER epoch milliseconds written from the journal's
-- injected dev.suspendo.core.Clock, and lease/timer queries compare against
-- that same clock (PostgresJournal instead owns time via now()).
--
-- Storage types: SQLite has no BOOLEAN (retryable is INTEGER 0/1/NULL) and
-- no native instant type (epoch millis). Payloads are verbatim TEXT.
--
-- PRIMARY KEY (workflow_id, step_name) and (workflow_id, timer_name) provide
-- the UNIQUE constraints the journal protocol needs.
-- NOTE for maintainers: comments here must not contain a semicolon character
-- — the journal executes this file statement-by-statement, split on that
-- character.

CREATE TABLE IF NOT EXISTS suspendo_step_journal (
    workflow_id   TEXT    NOT NULL,
    step_name     TEXT    NOT NULL,
    status        TEXT    NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    payload       TEXT    NULL,
    schema_hash   TEXT    NULL,
    error_message TEXT    NULL,
    retryable     INTEGER NULL,
    attempt       INTEGER NOT NULL DEFAULT 1,
    updated_at    INTEGER NOT NULL,
    leased_by     TEXT    NULL,
    lease_until   INTEGER NULL,
    PRIMARY KEY (workflow_id, step_name)
);

CREATE INDEX IF NOT EXISTS suspendo_step_journal_due
    ON suspendo_step_journal (lease_until ASC, updated_at ASC)
    WHERE status <> 'COMPLETED';

CREATE TABLE IF NOT EXISTS suspendo_timer_journal (
    workflow_id TEXT    NOT NULL,
    timer_name  TEXT    NOT NULL,
    due_at      INTEGER NOT NULL,
    status      TEXT    NOT NULL CHECK (status IN ('SCHEDULED', 'FIRED')),
    PRIMARY KEY (workflow_id, timer_name)
);

CREATE INDEX IF NOT EXISTS suspendo_timer_journal_due
    ON suspendo_timer_journal (due_at ASC)
    WHERE status = 'SCHEDULED';

CREATE TABLE IF NOT EXISTS suspendo_side_effect_journal (
    workflow_id     TEXT    NOT NULL,
    step_name       TEXT    NOT NULL,
    idempotency_key TEXT    NOT NULL,
    status          TEXT    NOT NULL CHECK (status IN ('INTENT_RECORDED', 'COMPLETED', 'FAILED')),
    payload         TEXT    NULL,
    error_message   TEXT    NULL,
    created_at      INTEGER NOT NULL,
    updated_at      INTEGER NOT NULL,
    PRIMARY KEY (workflow_id, step_name)
);

CREATE INDEX IF NOT EXISTS suspendo_side_effect_unknown
    ON suspendo_side_effect_journal (updated_at ASC)
    WHERE status = 'INTENT_RECORDED';

CREATE TABLE IF NOT EXISTS suspendo_workflows (
    workflow_id TEXT    NOT NULL PRIMARY KEY,
    status      TEXT    NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    updated_at  INTEGER NOT NULL,
    -- The admin fence (issue #223, the SQLite analogue of the Postgres
    -- db/V11__run_fence.sql column): a monotone counter every admin write
    -- bumps — provisioned here for fresh databases and added in place to
    -- journal files created before #223 by the open-time upgrade. Journals
    -- written before #223 take the DEFAULT 0 and fencing begins at the first
    -- admin write after the upgrade. SQLite runs no admin writes (no
    -- AdminWriteOps capability) — the column stays 0 and every guarded
    -- step write compares equal, the same anchor-and-compare shape.
    fence       INTEGER NOT NULL DEFAULT 0
);

-- Retention index (design notes D20, the SQLite analogue of the Postgres
-- db/V8__retention_indexes.sql pair): the prunable-candidate scan orders
-- terminal headers by updated_at ASC (the header's last verdict write is the
-- retention age), and terminal rows are the long-term minority so the partial
-- index keeps RUNNING rows out entirely. IF NOT EXISTS provisions it in place
-- on journal files created before D20.
CREATE INDEX IF NOT EXISTS suspendo_workflows_prunable
    ON suspendo_workflows (updated_at ASC)
    WHERE status IN ('COMPLETED', 'FAILED');

CREATE TABLE IF NOT EXISTS suspendo_schedules (
    schedule_id        TEXT    NOT NULL PRIMARY KEY,
    trigger_type       TEXT    NOT NULL CHECK (trigger_type IN ('CRON', 'ONE_SHOT')),
    cron_expr          TEXT    NULL,
    one_shot_at        INTEGER NULL,
    timezone           TEXT    NOT NULL,
    next_due_at        INTEGER NULL,
    last_fired_at      INTEGER NULL,
    active_workflow_id TEXT    NULL,
    status             TEXT    NOT NULL CHECK (status IN ('ACTIVE', 'PAUSED', 'COMPLETED')),
    overlap_policy     TEXT    NOT NULL CHECK (overlap_policy IN ('SKIP', 'ALLOW')),
    missed_run_policy  TEXT    NOT NULL CHECK (missed_run_policy IN ('SKIP_MISSED', 'FIRE_ONCE_LATEST')),
    catchup_window_ms  INTEGER NULL,
    updated_at         INTEGER NOT NULL
);

CREATE INDEX IF NOT EXISTS suspendo_schedules_due
    ON suspendo_schedules (next_due_at ASC, schedule_id ASC)
    WHERE status = 'ACTIVE';

CREATE TABLE IF NOT EXISTS suspendo_signals (
    signal_id        INTEGER PRIMARY KEY AUTOINCREMENT,
    workflow_id      TEXT    NOT NULL,
    signal_name      TEXT    NOT NULL,
    idempotency_key  TEXT    NULL,
    payload          TEXT    NULL,
    status           TEXT    NOT NULL CHECK (status IN ('PENDING', 'CONSUMED')),
    received_at      INTEGER NOT NULL,
    consumed_at      INTEGER NULL,
    consumed_by_wait TEXT    NULL,
    -- D19 updates-with-result — an update is a signal row bounded by
    -- expires_at (epoch millis from the journal clock). Once past it the
    -- row is terminal and the claim/wakeup scans skip it. Signals keep it NULL.
    expires_at       INTEGER NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS suspendo_signals_idempotency
    ON suspendo_signals (workflow_id, signal_name, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

CREATE INDEX IF NOT EXISTS suspendo_signals_pending
    ON suspendo_signals (workflow_id, signal_name, signal_id ASC)
    WHERE status = 'PENDING';

-- Retention index (design notes D20): per-workflow delete of signal rows in
-- both statuses for a prunable run — the table's PK is signal_id and the
-- other indexes are partial, so nothing else serves this delete.
CREATE INDEX IF NOT EXISTS suspendo_signals_workflow
    ON suspendo_signals (workflow_id);

CREATE TABLE IF NOT EXISTS suspendo_signal_waits (
    workflow_id      TEXT    NOT NULL,
    wait_name        TEXT    NOT NULL,
    signal_name      TEXT    NOT NULL,
    deadline         INTEGER NULL,
    status           TEXT    NOT NULL CHECK (status IN ('WAITING', 'RESOLVED', 'TIMED_OUT')),
    resolved_payload TEXT    NULL,
    -- D19 updates-with-result — the durable reply WorkflowContext.replyUpdate
    -- journals onto the resolved wait row (first reply wins, epoch millis)
    -- and UpdateHandle.reply polls.
    reply_payload    TEXT    NULL,
    replied_at       INTEGER NULL,
    PRIMARY KEY (workflow_id, wait_name)
);

CREATE INDEX IF NOT EXISTS suspendo_signal_waits_waiting
    ON suspendo_signal_waits (workflow_id, signal_name)
    WHERE status = 'WAITING';

CREATE INDEX IF NOT EXISTS suspendo_signal_waits_deadline
    ON suspendo_signal_waits (deadline ASC)
    WHERE status = 'WAITING' AND deadline IS NOT NULL;

CREATE TABLE IF NOT EXISTS suspendo_queue_items (
    item_id           INTEGER PRIMARY KEY AUTOINCREMENT,
    queue_name        TEXT    NOT NULL,
    deduplication_key TEXT    NULL,
    workflow_id       TEXT    NOT NULL UNIQUE,
    payload           TEXT    NULL,
    status            TEXT    NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD')),
    leased_by         TEXT    NULL,
    lease_until       INTEGER NULL,
    enqueued_at       INTEGER NOT NULL,
    updated_at        INTEGER NOT NULL,
    attempts          INTEGER NOT NULL DEFAULT 0,
    priority          INTEGER NOT NULL DEFAULT 0,
    claimed_at        INTEGER NULL
);

CREATE UNIQUE INDEX IF NOT EXISTS suspendo_queue_items_dedup
    ON suspendo_queue_items (queue_name, deduplication_key)
    WHERE deduplication_key IS NOT NULL;

-- Retried items re-enter PENDING with a fresh updated_at (retry time), so the
-- FIFO claim order is (updated_at, retried-last, item_id) inside each priority
-- band: fresh items keep enqueue order, a retried item never jumps ahead of
-- items enqueued before its failure, and the attempts>0 arm of the claim order
-- breaks same-millisecond ties in favor of fresh items (issue #106). The
-- priority DESC leading term (design notes D22, issue #167) orders dispatch
-- ahead of lower-priority bands and degenerates to the exact pre-D22 order
-- when every row carries the default 0.
CREATE INDEX IF NOT EXISTS suspendo_queue_items_pending
    ON suspendo_queue_items (queue_name, priority DESC, updated_at ASC, item_id ASC)
    WHERE status = 'PENDING';

CREATE INDEX IF NOT EXISTS suspendo_queue_items_running
    ON suspendo_queue_items (queue_name)
    WHERE status = 'RUNNING';

-- Trailing-window index for the dispatch rate gate (D22, issue #167): the
-- launch count `WHERE queue_name = ? AND claimed_at > ?` becomes a bounded
-- range scan. claimed_at is owned strictly by the journal's injected
-- dev.suspendo.core.Clock (epoch millis) — written by the lease UPDATE on
-- every launch (fresh claim, retry re-claim, expired-lease adoption) and
-- never cleared, so the budget survives journal restarts.
CREATE INDEX IF NOT EXISTS suspendo_queue_items_claimed
    ON suspendo_queue_items (queue_name, claimed_at DESC)
    WHERE claimed_at IS NOT NULL;

-- Outbound workflow events (design notes D21 — journaled latest-value publishes
-- over one additive table): one row per (workflow_id, event_name), the PRIMARY
-- KEY is the upsert target (latest write wins — a re-published name overwrites
-- payload and published_at in one statement, so a replayed body refreshes its
-- row instead of duplicating), and workflow_id prefixing it makes the PK double
-- as the retention-delete index (D20's children deletes run by workflow_id —
-- no companion index is needed here, unlike suspendo_signals whose PK starts
-- elsewhere). IF NOT EXISTS provisions it in place on journal files created
-- before D21 (issue #159), the same pattern that carried the retention indexes.
--
-- Clock contract (D4/D5, the embedded divergence): SQLite has no database
-- clock — published_at is owned strictly by the journal's injected
-- dev.suspendo.core.Clock (epoch millis), never an application-supplied
-- instant, and Suspendo.pollEvent's `after` bookmark only filters reads.
--
-- A row has no lifecycle: no consumption, no deadline, no first-reader-wins —
-- many readers poll one row until D20 retention prunes it with its run (the
-- retention store's DELETE ... WHERE workflow_id = ?). Payloads are verbatim
-- TEXT (no JSON validation — the Postgres `jsonb` backend is the enforcing
-- backend) and a published null value stays NULL.

CREATE TABLE IF NOT EXISTS suspendo_workflow_events (
    workflow_id  TEXT    NOT NULL,
    event_name   TEXT    NOT NULL,
    payload      TEXT    NULL,
    published_at INTEGER NOT NULL,
    PRIMARY KEY (workflow_id, event_name)
);

-- The operator pause/resume dispatch gate for durable queues (issue #291): one
-- row per paused (or once-paused) queue, `paused` defaulting to false. The
-- claim reads the flag inside its own BEGIN IMMEDIATE single-writer
-- transaction and returns nothing while it is set — so the poller needs no
-- change and an in-flight RUNNING item finishes normally (verdict writes are
-- never gated). Pause gates DISPATCH only: enqueue stays unbounded (the
-- refusal path stays maxDepth's), and parked items wait unclaimed while
-- paused.
--
-- The item table is the wrong home: the pause state must outlive item churn
-- (a completed, failed, pruned-away queue keeps its flag) and exist for empty
-- queues. The row — not the item rows — carries the state.
--
-- IF NOT EXISTS provisions it in place on journal files created before the
-- pause gate (issue #291), the same rerunnable-resource pattern that carried
-- the schedules, signals, and workflow-events tables.

CREATE TABLE IF NOT EXISTS suspendo_queue_controls (
    queue_name TEXT    NOT NULL PRIMARY KEY,
    paused     INTEGER NOT NULL DEFAULT 0
);
