package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.StepStatusCounts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking

/**
 * Health state of the Suspendo workers and their journal (issue #50), free of
 * any Spring Boot dependency — plain Spring users adapt [check]'s [State] to
 * their own endpoint / scheduler; the Boot starter wraps the same bean into an
 * actuator `HealthIndicator`.
 *
 * **Liveness read — deliberately the existing `StepStatusCounts` capability,
 * not a new one.** The issue offered `SELECT 1`-style or `statusCounts`
 * probes; every shipped journal (Postgres, SQLite, the testkit in-memory one)
 * already implements [StepStatusCounts] (issue #20 capability pattern), so
 * reusing it answers liveness over the same connection path a `SELECT 1`
 * would exercise, and the answer doubles as an operational detail (step rows
 * per status) at zero protocol cost. A journal without the capability reports
 * DOWN with that reason instead of pretending to be healthy.
 *
 * UP requires both: the workers are running ([isRunning]) **and** the journal
 * read succeeds. A failing read is DOWN with the failure message in
 * [State.details] — a `CancellationException` is never turned into DOWN (it is
 * the caller's cancellation, not the journal's).
 *
 * The suspend read bridges with `runBlocking` (same as the micrometer gauges
 * and the lifecycle drain): callers are health-probe threads, where a short
 * blocking await is expected.
 */
public class SuspendoHealth(
    private val journal: Journal,
    private val isRunning: () -> Boolean,
) {

    /**
     * Runs the check: one journal liveness read plus the worker running flag.
     * Pure — it holds no state, so callers schedule it at their own cadence.
     */
    // TooGenericExceptionCaught: any failure the journal read throws (JDBC
    // exceptions among them) must surface as DOWN with detail, not as a
    // health-probe error the caller has to map themselves.
    @Suppress("TooGenericExceptionCaught")
    public fun check(): State {
        if (!isRunning()) return State(up = false, details = mapOf(WORKERS to "stopped"))
        val counts = journal as? StepStatusCounts
            ?: return State(
                up = false,
                details = mapOf(
                    WORKERS to "running",
                    JOURNAL to "journal does not implement StepStatusCounts — no liveness read",
                ),
            )
        return try {
            val statusCounts = runBlocking { counts.statusCounts() }
            State(
                up = true,
                details = mapOf(
                    WORKERS to "running",
                    JOURNAL to "reachable",
                    STEP_COUNTS to statusCounts.toString(),
                ),
            )
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            State(
                up = false,
                details = mapOf(
                    WORKERS to "running",
                    JOURNAL to "unreachable: ${failure.message}",
                ),
            )
        }
    }

    /** Result of [check]: the up flag plus human-readable details per [DetailKey]. */
    public data class State(
        /** `true` only when the workers are running and the journal answered. */
        public val up: Boolean,
        /** Detail values keyed by [DetailKey]; adapt/serialize as needed. */
        public val details: Map<String, String>,
    )

    /** Keys used in [State.details]. */
    public companion object {

        /** Worker-pool state: `running` or `stopped`. */
        public const val WORKERS: String = "workers"

        /** Journal state: `reachable`, `unreachable: <failure>` or the missing-capability note. */
        public const val JOURNAL: String = "journal"

        /** Journal step rows per status (`{RUNNING=1, ...}`); present when UP. */
        public const val STEP_COUNTS: String = "stepCounts"
    }
}
