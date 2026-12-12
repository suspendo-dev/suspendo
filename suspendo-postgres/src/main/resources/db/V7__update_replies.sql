-- Suspendo updates-with-result (design notes, D19 — the thinnest caller-awaits-result
-- layer over the D17 signal tables; issue #112). Apply this migration after
-- V4__create_signals.sql before using WorkflowContext.awaitUpdate / replyUpdate,
-- Suspendo.sendUpdate, or UpdateHandle.reply; the module ships it as a resource and
-- never auto-migrates.
--
-- An update row IS a signal row: the same suspendo_signals row (PENDING/CONSUMED
-- lifecycle, FIFO per name, same partial-unique idempotency index), consumed by the
-- same resolveOrRegisterWait transaction. V7 is additive on the D17 tables only:
--
-- 1. reply_payload / replied_at on suspendo_signal_waits — the durable answer
--    WorkflowContext.replyUpdate journals onto the resolved wait row (first reply
--    wins; replay returns the same reply per D2) and UpdateHandle.reply polls.
-- 2. expires_at on suspendo_signals — an update, unlike a signal, promises a reply
--    and must not sit PENDING forever. Once Postgres now() passes expires_at the
--    row is terminal: the claim and wakeup scans skip it (never dropped silently,
--    never consumed late). Signals written by sendSignal keep expires_at NULL and
--    are unaffected.
--
-- Every statement is rerunnable (issue #243 finding 8): the module never
-- auto-migrates, so replaying this file against a schema that already carries
-- the columns is a clean no-op.

ALTER TABLE suspendo_signal_waits
    ADD COLUMN IF NOT EXISTS reply_payload jsonb NULL;

ALTER TABLE suspendo_signal_waits
    ADD COLUMN IF NOT EXISTS replied_at timestamptz NULL;

ALTER TABLE suspendo_signals
    ADD COLUMN IF NOT EXISTS expires_at timestamptz NULL;

-- Producer-side dedup/lookup index on the new column (NULL expires_at unaffected —
-- partial index mirrors the D17 pattern).
CREATE INDEX IF NOT EXISTS suspendo_signals_expires
    ON suspendo_signals (expires_at ASC)
    WHERE status = 'PENDING' AND expires_at IS NOT NULL;
