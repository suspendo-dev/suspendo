package dev.suspendo.core

/**
 * What the engine does when a replayed step's journaled schema hash differs
 * from the hash the current code computes (design notes, D10 v2; issue #268).
 * The comparison happens on the `COMPLETED` lookup branch, before any decode,
 * for every step overload — typed and raw — that shares the guarded lookup,
 * and requires both hashes to be non-null ([isSchemaMismatch]): a NULL
 * recorded hash is a pre-guardrail row (or a testkit-double completion) and
 * never mismatches.
 */
public enum class SchemaMismatchPolicy {

    /**
     * The default: log one structured warning (`workflowId`, `stepName`,
     * recorded vs current hash) through the engine's logger and continue —
     * the recorded payload is decoded as normal. Warn-by-default because the
     * false-positive analysis (a package move without `@SerialName`, an added
     * defaulted field — both change the descriptor while the wire JSON is
     * identical) makes fail-fast-by-default a rolling-deploy breaker.
     */
    WARN_AND_CONTINUE,

    /**
     * Abort the step with [StepSchemaMismatchException] before the codec runs,
     * so downstream steps never consume drifted data. The explicit opt-in for
     * CI and staging.
     */
    FAIL_FAST,

    /**
     * Proceed silently — no warning, no failure. The escape hatch for
     * intentional additive migrations the operator has already reviewed.
     */
    IGNORE,
}

/**
 * The D10 v2 mismatch rule: a mismatch requires BOTH hashes non-null and
 * different. A NULL on either side never mismatches — the recorded side can
 * be NULL on pre-guardrail rows and D13-legacy rows (and the suspendo-test
 * doubles that complete steps without a hash), the current-code side on no
 * real path today (the engine always computes a hash), but the rule is
 * written symmetrically so both guardrails hold by construction.
 */
internal fun isSchemaMismatch(recordedHash: String?, currentHash: String?): Boolean =
    recordedHash != null && currentHash != null && recordedHash != currentHash
