-- The operator pause/resume dispatch gate for durable queues (issue #291).
-- Apply this migration after V12__add_step_schema_hash.sql before upgrading the
-- library past 0.11.x; the module ships it as a resource and never auto-migrates.
--
-- One additive table: one row per paused (or once-paused) queue —
-- `paused boolean NOT NULL DEFAULT false` under the queue name primary key.
-- `QueueJournal.claimNextItem` reads the flag inside its existing per-queue
-- advisory lock (`pg_advisory_xact_lock(hashtext('suspendo_queue:<name>'))`)
-- and returns `null` while it is set — so `QueuePoller` needs no change and an
-- in-flight RUNNING item finishes normally (verdict writes are never gated).
-- Pause gates DISPATCH only: enqueue stays unbounded (the refusal path stays
-- maxDepth's), and parked items wait unclaimed while paused.
--
-- The item table is the wrong home: the pause state must outlive item churn
-- (a completed, failed, pruned-away queue keeps its flag) and exist for empty
-- queues. The row — not the item rows — carries the state.
--
-- Every statement is rerunnable (issue #243 finding 8): the module never
-- auto-migrates, so replaying this file against a schema that already carries
-- the table is a clean no-op.

CREATE TABLE IF NOT EXISTS suspendo_queue_controls (
    queue_name text PRIMARY KEY,
    paused boolean NOT NULL DEFAULT false
);
