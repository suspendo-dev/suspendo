-- Suspendo side-effect journal (design notes, D12 — write-ahead intent
-- journaling for external side effects). Apply this migration after
-- V1__create_step_journal.sql before using WorkflowContext.sideEffect;
-- the module ships it as a resource and never auto-migrates.
--
-- Clock contract: created_at and updated_at are owned strictly by Postgres
-- via now() — the application never passes timestamps for those columns.
--
-- PRIMARY KEY (workflow_id, step_name) enforces atomic first-writer intent
-- registration: INSERT ... ON CONFLICT DO NOTHING pins the first committed
-- idempotency_key forever and distinguishes first-writer from replay/race.
-- Payloads are stored as jsonb (D13): valid JSON, normalized by Postgres.

CREATE TABLE IF NOT EXISTS suspendo_side_effect_journal (
    workflow_id     text        NOT NULL,
    step_name       text        NOT NULL,
    idempotency_key text        NOT NULL,
    status          text        NOT NULL CHECK (status IN ('INTENT_RECORDED', 'COMPLETED', 'FAILED')),
    payload         jsonb       NULL,
    error_message   text        NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workflow_id, step_name)
);

-- Partial index for operator/reconciler discovery of unresolved intents
-- (W2-W4 crashes or timeouts under FAIL_WITH_MANUAL_RESOLUTION).
CREATE INDEX IF NOT EXISTS suspendo_side_effect_unknown
    ON suspendo_side_effect_journal (updated_at ASC)
    WHERE status = 'INTENT_RECORDED';
