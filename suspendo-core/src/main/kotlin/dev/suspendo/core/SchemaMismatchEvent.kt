package dev.suspendo.core

/**
 * One replay-time schema mismatch the engine observed on a `COMPLETED` step
 * lookup (design notes, D10 v2; issue #268) — the engine fact the
 * `suspendo.step.schema.mismatch` counter is bound to. The engine carries no
 * metrics dependency; hosts subscribe through [Suspendo.workflow]'s
 * `onSchemaMismatch` hook, which fires once per detected mismatch before the
 * [SchemaMismatchPolicy] reacts — under [SchemaMismatchPolicy.FAIL_FAST] too,
 * and under [SchemaMismatchPolicy.IGNORE] where the counter is the only
 * signal. The observed [policy] rides the event so a binder can tag or filter.
 */
public data class SchemaMismatchEvent(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val recordedHash: String,
    public val currentHash: String,
    public val policy: SchemaMismatchPolicy,
)
