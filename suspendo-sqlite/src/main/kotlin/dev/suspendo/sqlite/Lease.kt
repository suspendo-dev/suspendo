package dev.suspendo.sqlite

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import java.time.Instant
import java.util.UUID

/** Identifies a worker instance owning step leases (design notes, D5). */
@JvmInline
public value class WorkerId(public val value: String) {
    init {
        require(value.isNotBlank()) { "workerId must not be blank" }
    }

    override fun toString(): String = value

    public companion object {
        /** Generates a unique worker identifier for one process or worker instance. */
        public fun random(): WorkerId = WorkerId("worker-${UUID.randomUUID()}")
    }
}

/**
 * Non-terminal journal row claimed via [SqliteJournal.claimNext].
 * [leaseUntil] is the journal's injected [dev.suspendo.core.Clock] time
 * (`clock.now() + leaseDuration`), owned by [leasedBy].
 */
public data class ClaimedRun(
    public val workflowId: WorkflowId,
    public val stepName: String,
    public val attempt: Int,
    public val leasedBy: WorkerId,
    public val leaseUntil: Instant,
) {
    /** The claimed row as a [StepRef]. */
    public val ref: StepRef get() = StepRef(workflowId, stepName)
}
