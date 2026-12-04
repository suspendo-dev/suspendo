-- Journal retention indexes (design notes, D20 — opt-in bounded deletion of
-- terminal-run history). Apply this migration after V1__create_step_journal.sql
-- and V4__create_signals.sql before using Suspendo.prune / Suspendo.countPrunable;
-- the module ships it as a resource and never auto-migrates.
--
-- The existing V1–V7 DDL does not serve the prune path: suspendo_workflows
-- carries only its primary key (no index touches `status` or `updated_at`, so
-- the prunable-candidate scan would be a full table scan), and suspendo_signals
-- has no `workflow_id` index at all (its PK is signal_id; the V4/V7 indexes are
-- partial on pending/idempotency/expires). Exactly two indexes are needed:
--
-- 1. Prunable-candidate scan for RetentionOps.countPrunable / prune (D20):
--    terminal rows are the long-term minority, so the partial index keeps
--    RUNNING rows out entirely; the scan orders by updated_at ASC (the
--    header's last verdict write is the retention age).
-- 2. Per-workflow delete of signal rows (both statuses) for a prunable run —
--    every other child delete is already served, because workflow_id prefixes
--    the primary keys of suspendo_step_journal, suspendo_timer_journal,
--    suspendo_side_effect_journal, and suspendo_signal_waits, and
--    suspendo_queue_items.workflow_id is UNIQUE.

CREATE INDEX IF NOT EXISTS suspendo_workflows_prunable
    ON suspendo_workflows (updated_at ASC)
    WHERE status IN ('COMPLETED', 'FAILED');

CREATE INDEX IF NOT EXISTS suspendo_signals_workflow
    ON suspendo_signals (workflow_id);
