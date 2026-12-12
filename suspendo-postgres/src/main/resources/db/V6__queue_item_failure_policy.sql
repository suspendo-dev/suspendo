-- Suspendo durable queue failure policy (design notes, D18; issue #106 — the
-- per-queue retry cap and the DEAD dead-letter state). Apply this migration
-- after V5__create_queue_items.sql before using QueueSpec(maxFailures > 0) or
-- QueueJournal.retryItem / deadLetterItem; the module ships it as a resource
-- and never auto-migrates.
--
-- attempts counts failed consumer executions on the ITEM row. The
-- deterministic workflow id `queue:<queueName>:<itemId>` never encodes the
-- attempt, so a retried item is the same workflow resuming from its journal.
--
-- The same clock contract as V5: updated_at and lease_until are owned
-- strictly by Postgres via now(); retryItem sets lease_until = now() + delay
-- as the re-claim gate for the PENDING row.
--
-- Every statement is rerunnable (issue #243 finding 8): the module never
-- auto-migrates, so replaying this file against a schema that already carries
-- the change is a clean no-op, the V1-V5 IF NOT EXISTS convention.

ALTER TABLE suspendo_queue_items
    ADD COLUMN IF NOT EXISTS attempts int NOT NULL DEFAULT 0;

-- Widen the status check with the terminal DEAD state.
ALTER TABLE suspendo_queue_items DROP CONSTRAINT IF EXISTS suspendo_queue_items_status_check;
ALTER TABLE suspendo_queue_items
    ADD CONSTRAINT suspendo_queue_items_status_check
    CHECK (status IN ('PENDING', 'RUNNING', 'COMPLETED', 'FAILED', 'DEAD'));

-- Retried items re-enter PENDING with a fresh updated_at (retry time), so the
-- FIFO claim order becomes (updated_at, retried-last, item_id): fresh items
-- keep updated_at == enqueued_at == enqueue order, and a retried item never
-- jumps ahead of items enqueued before its failure — the attempts>0 arm
-- breaks same-timestamp ties in favor of fresh items.
DROP INDEX IF EXISTS suspendo_queue_items_pending;
CREATE INDEX IF NOT EXISTS suspendo_queue_items_pending
    ON suspendo_queue_items (queue_name, updated_at ASC, item_id ASC)
    WHERE status = 'PENDING';
