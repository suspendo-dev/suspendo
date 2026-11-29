package dev.suspendo.core

/**
 * Entry point of the M1 engine (design notes, D2). Sketch of the DSL surface —
 * the runtime semantics live in the journal protocol, not in user code:
 *
 * ```
 * suspendo.workflow("order-fulfillment") {
 *     val order  = step("fetch")  { repo.load(orderId) }
 *     val charge = step("charge", retry = Backoff.exponential()) { stripe.charge(order) }
 *     delayUntil("remind", 24.hours)
 *     step("notify") { mailer.send(order.email, "paid: ${charge.amount}") }
 * }
 * ```
 *
 * `step(name) { ... }`:
 *  1. looks up the journal — a *completed* record for `(workflowId, name)`
 *     returns the recorded payload without re-running the block;
 *  2. otherwise runs the block and journals the result. Replaying a step that
 *     was *running* at crash time re-executes the block: step bodies must be
 *     idempotent (documented loudly).
 *
 * Not implemented yet — this file is the M1 anchor for API discussions.
 */
public object Suspendo {
    public const val VERSION: String = "0.0.1-SNAPSHOT"
}
