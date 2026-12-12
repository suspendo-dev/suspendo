-- Suspendo queue controls (design notes, D22 — issue #167: enqueue-time priority,
-- DB-clock dispatch rate limits, and atomic bounded-depth rejection). Apply this
-- migration after V9__workflow_events.sql before using Suspendo.enqueue(priority),
-- QueueSpec(maxLaunchesPerSecond) or QueueJournal.enqueue(maxDepth) — the module
-- ships it as a resource and never auto-migrates.
--
-- The first queue migration that adds no table — two columns on the existing
-- suspendo_queue_items plus the index swap the V6 migration pioneered.
--
-- Clock contract (D4/D5/D18): claimed_at is owned strictly by Postgres via now()
-- and is written by the lease UPDATE on every launch (fresh claim, retry re-claim,
-- expired-lease adoption). It is never cleared: the trailing one-second launch
-- window counts the rows themselves, so the budget is global across workers on one
-- journal database and survives restarts.
--
-- Every statement is rerunnable (issue #243 finding 8): the module never
-- auto-migrates, so replaying this file against a schema that already carries
-- the columns and indexes is a clean no-op.

ALTER TABLE suspendo_queue_items
    ADD COLUMN IF NOT EXISTS priority int NOT NULL DEFAULT 0;

ALTER TABLE suspendo_queue_items
    ADD COLUMN IF NOT EXISTS claimed_at timestamptz NULL;

-- Prioritized claim index: the D22 claim order (priority DESC, updated_at ASC,
-- item_id ASC) for prioritized queues, degenerating to the exact pre-D22
-- (updated_at, item_id) order when every row carries the default 0. Replaces the
-- V6 partial index by the same drop/recreate the failure policy used (the
-- fresh-before-retried tie-break lives only in the claim query's CASE arm and
-- needs no index term). The leading (queue_name, priority DESC) prefix also backs
-- the bounded-depth PENDING count.
DROP INDEX IF EXISTS suspendo_queue_items_pending;
CREATE INDEX IF NOT EXISTS suspendo_queue_items_pending
    ON suspendo_queue_items (queue_name, priority DESC, updated_at ASC, item_id ASC)
    WHERE status = 'PENDING';

-- Trailing-window index for the dispatch rate gate (D22): the launch count
-- `WHERE queue_name = ? AND claimed_at > now() - interval '1 second'` becomes a
-- bounded range scan instead of a full-queue scan.
CREATE INDEX IF NOT EXISTS suspendo_queue_items_claimed
    ON suspendo_queue_items (queue_name, claimed_at DESC)
    WHERE claimed_at IS NOT NULL;
