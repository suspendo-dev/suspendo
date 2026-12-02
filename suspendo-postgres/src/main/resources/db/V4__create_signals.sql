-- Suspendo signals (design notes, D17 — yield-model external events over
-- additive signal tables, reusing D4 wakeup and D7 payloads). Apply this
-- migration after V1__create_step_journal.sql before using
-- WorkflowContext.awaitSignal / awaitSignalOrNull, Suspendo.sendSignal, or
-- SignalPoller; the module ships it as a resource and never auto-migrates.
--
-- Clock contract (D4/D5/D17): received_at and consumed_at are owned strictly
-- by Postgres via now(). Signal-wait deadlines are gated by both the scan
-- clock and Postgres now() so a host clock ahead of the database can never
-- wake or time out a wait early.
--
-- Payloads are stored as jsonb (D13): valid JSON, normalized by Postgres.

CREATE TABLE IF NOT EXISTS suspendo_signals (
    signal_id        bigserial   PRIMARY KEY,
    workflow_id      text        NOT NULL,
    signal_name      text        NOT NULL,
    idempotency_key  text        NULL,
    payload          jsonb       NULL,
    status           text        NOT NULL CHECK (status IN ('PENDING', 'CONSUMED')),
    received_at      timestamptz NOT NULL DEFAULT now(),
    consumed_at      timestamptz NULL,
    consumed_by_wait text        NULL
);

-- Producer deduplication across both PENDING and CONSUMED signals when an
-- idempotency_key is supplied; NULL keys remain unrestricted (at-least-once).
CREATE UNIQUE INDEX IF NOT EXISTS suspendo_signals_idempotency
    ON suspendo_signals (workflow_id, signal_name, idempotency_key)
    WHERE idempotency_key IS NOT NULL;

-- FIFO claim index: earliest PENDING signal per (workflow_id, signal_name).
CREATE INDEX IF NOT EXISTS suspendo_signals_pending
    ON suspendo_signals (workflow_id, signal_name, signal_id ASC)
    WHERE status = 'PENDING';

CREATE TABLE IF NOT EXISTS suspendo_signal_waits (
    workflow_id      text        NOT NULL,
    wait_name        text        NOT NULL,
    signal_name      text        NOT NULL,
    deadline         timestamptz NULL,
    status           text        NOT NULL CHECK (status IN ('WAITING', 'RESOLVED', 'TIMED_OUT')),
    resolved_payload jsonb       NULL,
    PRIMARY KEY (workflow_id, wait_name)
);

-- Wakeup scan index for signal arrival (matching WAITING waits to PENDING signals).
CREATE INDEX IF NOT EXISTS suspendo_signal_waits_waiting
    ON suspendo_signal_waits (workflow_id, signal_name)
    WHERE status = 'WAITING';

-- Wakeup scan index for timed waits (deadline expiry gated by Postgres now()).
CREATE INDEX IF NOT EXISTS suspendo_signal_waits_deadline
    ON suspendo_signal_waits (deadline ASC)
    WHERE status = 'WAITING' AND deadline IS NOT NULL;
