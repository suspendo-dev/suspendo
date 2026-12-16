-- The per-step schema hash (design notes, D10 v2 — issue #267). Apply this
-- migration after V11__run_fence.sql before upgrading the library past 0.10.x;
-- the module ships it as a resource and never auto-migrates.
--
-- One additive column: a nullable SHA-256 fingerprint of the step's decoded
-- shape (canonical SerialDescriptor tree for typed steps, the "raw" token for
-- untyped ones) written by the engine's completion path with every COMPLETED
-- step row. The hash is of the decoded shape, never the stored bytes — a
-- D13-wrapped payload hashes identically to an unwrapped one.
--
-- Upgrade story: pre-V12 completions carry no hash and keep NULL forever —
-- append-only discipline (D2/D10) never rewrites recorded rows, and a NULL
-- hash is a pre-guardrail row that never mismatches (the replay-time
-- compatibility check is D10 v2 slice 2; this column is only written here).

ALTER TABLE suspendo_step_journal
    ADD COLUMN IF NOT EXISTS schema_hash text NULL;
