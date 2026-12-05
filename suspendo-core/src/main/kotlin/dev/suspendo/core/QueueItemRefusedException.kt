package dev.suspendo.core

/**
 * Typed refusal of a queue-item enqueue awaited via [Suspendo.enqueueAndAwait] /
 * [Suspendo.enqueueAndAwaitOrNull] (design notes, D22; issue #167): the enqueue
 * returned [EnqueueResult.Refused] because the queue's [maxDepth] cap was already
 * reached — no item row was ever persisted, so there is nothing to poll for and the
 * wait cannot start. Raised immediately, before the poll loop.
 *
 * `null` from [Suspendo.enqueueAndAwaitOrNull] stays reserved for the timeout (the
 * D17/D18 convention): a refusal is a typed failure, never a `null`. [currentDepth]
 * is the PENDING count read under the per-queue lock inside the refusing enqueue
 * transaction — exactly the number [QueueJournal.queueDepth] reported at refusal time.
 */
public class QueueItemRefusedException(
    public val queueName: String,
    public val maxDepth: Long,
    public val currentDepth: Long,
) : SuspendoException(
    "enqueue onto '$queueName' was refused: the queue is at its bounded depth " +
        "($currentDepth PENDING items, maxDepth $maxDepth); no item was persisted — " +
        "reduce the queue depth or raise maxDepth, and retry the enqueue",
)
