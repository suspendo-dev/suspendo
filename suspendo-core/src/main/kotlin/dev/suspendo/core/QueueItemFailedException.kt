package dev.suspendo.core

/**
 * Typed terminal failure of a queue item awaited via [Suspendo.enqueueAndAwait] /
 * [Suspendo.enqueueAndAwaitOrNull] (design notes, D18; issue #108).
 *
 * Raised in both terminal-failure cases:
 * - [QueueItemStatus.FAILED] — the consumer workflow exited with an unhandled failure
 *   and the queue has no failure policy (`QueueSpec.maxFailures = 0`), or
 * - [QueueItemStatus.DEAD] — the consumer failed past the opt-in [QueueSpec.maxFailures]
 *   cap and the item was dead-lettered.
 *
 * The consumer's own exception never crosses the process boundary: the item row records
 * only the status and the attempt count, so [status] / [attempts] are what a producer can
 * observe — inspect the consumer workflow [workflowId] or the worker logs for the cause.
 * On [Suspendo.enqueueAndAwaitOrNull] this exception is still raised for `FAILED` / `DEAD`;
 * `null` there means only that [Suspendo.enqueueAndAwaitOrNull]'s timeout elapsed without
 * a terminal outcome (the `awaitSignalOrNull` convention, D17).
 */
// LongParameterList: the exception carries the full item identity a producer can act on
// (id, queue, workflow, terminal status, retry counter) — every field is part of the surface.
@Suppress("LongParameterList")
public class QueueItemFailedException(
    public val itemId: QueueItemId,
    public val queueName: String,
    public val workflowId: WorkflowId,
    public val status: QueueItemStatus,
    public val attempts: Int,
) : SuspendoException(
    "queue item $itemId on '$queueName' reached terminal status $status " +
        "after $attempts failed execution(s); the consumer's exception is not carried across " +
        "the process boundary — inspect workflow ${workflowId.value} or the consumer worker logs",
)
