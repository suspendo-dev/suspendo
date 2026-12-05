-- Suspendo outbound workflow events (design notes, D21 — journaled latest-value
-- publishes over one additive table). Apply this migration after
-- V1__create_step_journal.sql before using WorkflowContext.publishEvent or
-- Suspendo.pollEvent; the module ships it as a resource and never auto-migrates.
--
-- One row per (workflow_id, event_name): the PRIMARY KEY is the upsert target
-- (latest write wins — a re-published name overwrites payload and published_at
-- in one statement, so a replayed body refreshes its row instead of duplicating),
-- and workflow_id prefixing it makes the PK double as the retention-delete index
-- (D20's children deletes run by workflow_id — no V8-style companion index is
-- needed here, unlike suspendo_signals whose PK starts elsewhere).
--
-- Clock contract (D4/D5): published_at is owned strictly by Postgres — the
-- DEFAULT now() and the upsert both write it; the application never passes a
-- timestamp for it, and Suspendo.pollEvent's `after` bookmark only filters reads.
--
-- A row has no lifecycle: no consumption, no deadline, no first-reader-wins —
-- many readers poll one row until D20 retention prunes it with its run
-- (deleteRunChildren carries the table's one DELETE ... WHERE workflow_id = ?).
--
-- Payloads are stored as jsonb (D13): valid JSON, normalized by Postgres; a
-- published null value stays NULL.

CREATE TABLE IF NOT EXISTS suspendo_workflow_events (
    workflow_id  TEXT        NOT NULL,
    event_name   TEXT        NOT NULL,
    payload      jsonb       NULL,
    published_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workflow_id, event_name)
);
