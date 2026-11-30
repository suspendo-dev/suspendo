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
 * `retry` and `delayUntil` from the early M1 sketch are separate issues —
 * this object carries only the step execution semantics.
 */
public object Suspendo {
    public const val VERSION: String = "0.0.1-SNAPSHOT"

    /**
     * Runs one workflow invocation: creates a fresh [WorkflowContext] (fresh
     * per-invocation step-name registry) and executes [block]. Never blocks —
     * everything is `suspend` on top of the [Journal] protocol (D1).
     */
    public suspend fun <T> workflow(
        workflowId: WorkflowId,
        journal: Journal,
        block: suspend WorkflowContext.() -> T,
    ): T = WorkflowContext(workflowId, journal).block()
}
