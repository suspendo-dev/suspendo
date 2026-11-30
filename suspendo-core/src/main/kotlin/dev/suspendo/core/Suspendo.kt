package dev.suspendo.core

/**
 * Entry point of the M1 engine (design notes, D2).
 *
 * ```
 * Suspendo.workflow(WorkflowId("order-1"), journal) {
 *     val charge = step("charge") { paymentGateway.charge(order) }
 *     step("notify") { mailer.send(order.email, "paid: $charge") }
 * }
 * ```
 *
 * Each [workflow] invocation runs the body against the given [Journal].
 * Steps already recorded as completed for this [WorkflowId] are skipped —
 * their recorded payloads are returned without re-running the block — so
 * replaying the same workflow id after a crash resumes from exactly where
 * the run stopped. See [WorkflowContext.step] for the full execution
 * semantics and the step idempotency contract.
 *
 * A body that calls [WorkflowContext.delayUntil] while its timer is pending
 * ends the invocation with a [WorkflowYieldedException] — the caller at the
 * invocation boundary (worker loop, test) lets the run go and leaves the
 * wake-up to the [TimerPoller].
 *
 * `retry` (issue #3) remains separate — this object carries the step and
 * durable-sleep execution semantics.
 */
public object Suspendo {
    public const val VERSION: String = "0.0.1-SNAPSHOT"

    /**
     * Runs one workflow invocation: creates a fresh [WorkflowContext] (fresh
     * per-invocation name registries) and executes [block]. Never blocks —
     * everything is `suspend` on top of the [Journal] protocol (D1).
     *
     * The [clock] is the engine's time source — durable sleeps
     * ([WorkflowContext.delayUntil]) read it. Production wiring passes
     * [Clock.system] (the default); tests pass a virtual clock such as the
     * suspendo-test `VirtualClock`.
     */
    // LongParameterList: the fourth parameter is the injectable clock —
    // virtual-time tests require it, and it defaults to Clock.system so
    // existing call sites are unchanged.
    @Suppress("LongParameterList")
    public suspend fun <T> workflow(
        workflowId: WorkflowId,
        journal: Journal,
        clock: Clock = Clock.system,
        block: suspend WorkflowContext.() -> T,
    ): T = WorkflowContext(workflowId, journal, clock).block()
}
