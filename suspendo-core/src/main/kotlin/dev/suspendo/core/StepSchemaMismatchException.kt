package dev.suspendo.core

/**
 * Thrown when a replayed step's journaled schema hash differs from the hash
 * the current code computes and the step runs under
 * [SchemaMismatchPolicy.FAIL_FAST] (design notes, D10 v2; issue #268). Raised
 * on the `COMPLETED` lookup branch **before** the payload is decoded, so no
 * downstream code ever consumes drifted data; the step's retry budget is not
 * spent on it — a schema mismatch is a code/data conflict, not a transient
 * failure. The recorded hash is what the pre-bump run wrote (issue #267); the
 * current hash is what the replaying code computes now.
 */
// LongParameterList: the exception carries the full mismatch identity an
// operator can act on (workflow, step, both hashes, the declared version).
@Suppress("LongParameterList")
public class StepSchemaMismatchException(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val recordedHash: String,
    public val currentHash: String,
    public val schemaVersion: Int,
) : SuspendoException(
    "Step '$stepName' in workflow '$workflowId' recorded schema hash '$recordedHash' but the " +
        "current code computes '$currentHash' (schema version $schemaVersion) — the journaled " +
        "payload predates the step's declared schema; bump 'version' intentionally and replay " +
        "under a fresh workflow id, or opt into SchemaMismatchPolicy.IGNORE",
)
