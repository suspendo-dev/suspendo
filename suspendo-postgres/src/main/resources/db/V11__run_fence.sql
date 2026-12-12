-- The run header's admin fence (design notes, D20 amendment — issue #223: a
-- stale writer can resurrect a killed run). Apply this migration after
-- V10__queue_controls.sql before upgrading the library past 0.8.x; the module
-- ships it as a resource and never auto-migrates.
--
-- One additive column: a monotone counter on the run header that every
-- AdminWriteOps write (kill, retry) bumps by one in its own transaction. The
-- engine's guarded access anchors the fence at an invocation's first touch and
-- compares it at every journaled step write — a mismatch aborts the stale
-- invocation (WorkflowFenceChangedException) instead of letting its writes
-- resurrect the killed run's step marks and FAILED header. No per-statement
-- SQL changes on the step writes: the check lives at the guard.
--
-- Upgrade story: existing rows take the DEFAULT 0 — every journal since the
-- first admin write after this migration fences correctly; runs killed before
-- the upgrade were FAILED-with-"killed by admin" steps and stay dead through
-- the existing claim-scan arm that refuses them.

ALTER TABLE suspendo_workflows
    ADD COLUMN IF NOT EXISTS fence bigint NOT NULL DEFAULT 0;
