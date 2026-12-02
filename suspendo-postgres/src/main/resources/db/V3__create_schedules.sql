-- Suspendo scheduled workflows (design notes, D16 — code-declared startup
-- reconciliation over an additive schedules table). Apply this migration after
-- V1__create_step_journal.sql before using Suspendo.applySchedules or
-- SchedulePoller; the module ships it as a resource and never auto-migrates.
--
-- Clock contract (D4/D5/D16): updated_at is owned strictly by Postgres via now().
-- next_due_at stores the JVM-computed UTC instant (from ZonedDateTime in the
-- schedule's IANA timezone), and claimDueSchedule gates eligibility against
-- Postgres now() with FOR UPDATE SKIP LOCKED.

CREATE TABLE IF NOT EXISTS suspendo_schedules (
    schedule_id        text        NOT NULL PRIMARY KEY,
    trigger_type       text        NOT NULL CHECK (trigger_type IN ('CRON', 'ONE_SHOT')),
    cron_expr          text        NULL,
    one_shot_at        timestamptz NULL,
    timezone           text        NOT NULL,
    next_due_at        timestamptz NULL,
    last_fired_at      timestamptz NULL,
    active_workflow_id text        NULL,
    status             text        NOT NULL CHECK (status IN ('ACTIVE', 'PAUSED', 'COMPLETED')),
    overlap_policy     text        NOT NULL CHECK (overlap_policy IN ('SKIP', 'ALLOW')),
    missed_run_policy  text        NOT NULL CHECK (missed_run_policy IN ('SKIP_MISSED', 'FIRE_ONCE_LATEST')),
    catchup_window_ms  bigint      NULL,
    updated_at         timestamptz NOT NULL DEFAULT now()
);

-- Partial index matching claimDueSchedule's scan filter and ordering so
-- PAUSED and COMPLETED schedules never enter the hot index.
CREATE INDEX IF NOT EXISTS suspendo_schedules_due
    ON suspendo_schedules (next_due_at ASC, schedule_id ASC)
    WHERE status = 'ACTIVE';
