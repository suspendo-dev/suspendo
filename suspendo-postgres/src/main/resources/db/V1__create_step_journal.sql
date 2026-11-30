-- Suspendo step journal (design notes, D3 — journal-first storage).
-- Apply this migration to the database before using PostgresJournal; the
-- module ships it as a resource and never auto-migrates.
--
-- Clock contract: time is owned by the database. updated_at is written by
-- now() on every insert/update — the application never passes timestamps, so
-- the lease/timer queries of later tasks (D4/D5) can compare against
-- database time only.
--
-- PRIMARY KEY (workflow_id, step_name) provides the UNIQUE constraint the
-- M1 issue asks for; attempt and updated_at are maintained by the journal's
-- upserts (see PostgresJournal).

CREATE TABLE IF NOT EXISTS suspendo_step_journal (
    workflow_id   text        NOT NULL,
    step_name     text        NOT NULL,
    status        text        NOT NULL CHECK (status IN ('RUNNING', 'COMPLETED', 'FAILED')),
    payload       jsonb       NULL,
    error_message text        NULL,
    retryable     boolean     NULL,
    attempt       int         NOT NULL DEFAULT 1,
    updated_at    timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workflow_id, step_name)
);
