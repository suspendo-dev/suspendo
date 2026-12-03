-- Suspendo durable queues (design notes, D18 — durable workflow dispatch with
-- a per-queue concurrency lease gate over one additive table). Apply this
-- migration after V1__create_step_journal.sql before using Suspendo.enqueue or
-- QueuePoller; the module ships it as a resource and never auto-migrates.
--
-- Clock contract (D5/D18): enqueued_at, updated_at, and lease_until are owned
-- strictly by Postgres via now().
--
-- Payloads are stored as jsonb (D13): valid JSON, normalized by Postgres.

CREATE TABLE IF NOT EXISTS suspendo_queue_items (
    item_id           bigserial   PRIMARY KEY,
    queue_name        text        NOT NULL,
    deduplication_key text        NULL,
    workflow_id       text        NOT NULL UNIQUE,
    payload           jsonb       NULL,
    status            text        NOT NULL CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED')),
    leased_by         text        NULL,
    lease_until       timestamptz NULL,
    enqueued_at       timestamptz NOT NULL DEFAULT now(),
    updated_at        timestamptz NOT NULL DEFAULT now()
);

-- Producer deduplication when deduplication_key is supplied; NULL keys remain unrestricted.
CREATE UNIQUE INDEX IF NOT EXISTS suspendo_queue_items_dedup
    ON suspendo_queue_items (queue_name, deduplication_key)
    WHERE deduplication_key IS NOT NULL;

-- FIFO claim index: oldest PENDING item per queue.
CREATE INDEX IF NOT EXISTS suspendo_queue_items_pending
    ON suspendo_queue_items (queue_name, item_id ASC)
    WHERE status = 'PENDING';

-- Active-slot index for per-queue maxConcurrency gating and lease-expiry adoption.
CREATE INDEX IF NOT EXISTS suspendo_queue_items_running
    ON suspendo_queue_items (queue_name)
    WHERE status = 'RUNNING';
