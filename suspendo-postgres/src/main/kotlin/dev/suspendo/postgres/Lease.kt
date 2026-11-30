package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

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
 * Non-terminal journal row claimed via [PostgresJournal.claimNext].
 * [leaseUntil] is database time (`now() + leaseDuration`), owned by [leasedBy].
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

/**
 * Lease and polling cadence for [PostgresWorker] (design notes, D5).
 * Lease expiry is always judged by Postgres `now()`; intervals only pace local loops.
 */
public data class LeasePolicy(
    public val leaseDuration: Duration = DEFAULT_LEASE_DURATION,
    public val heartbeatInterval: Duration = leaseDuration / 3,
    public val adoptionInterval: Duration = DEFAULT_ADOPTION_INTERVAL,
) {
    init {
        require(
            leaseDuration.inWholeMilliseconds > 0 &&
                heartbeatInterval.inWholeMilliseconds > 0 &&
                adoptionInterval.inWholeMilliseconds > 0,
        ) { "lease durations and intervals must be at least 1ms: $this" }
        require(heartbeatInterval < leaseDuration) {
            "heartbeatInterval ($heartbeatInterval) must be shorter than leaseDuration ($leaseDuration)"
        }
    }

    public companion object {
        /** Default lease lifetime for active and adopted steps. */
        public val DEFAULT_LEASE_DURATION: Duration = 30.seconds

        /** Default pause between empty adoption polls. */
        public val DEFAULT_ADOPTION_INTERVAL: Duration = 1.seconds
    }
}
