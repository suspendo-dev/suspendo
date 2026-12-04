package dev.suspendo.core

/**
 * Typed failure of a queue await whose item row vanished mid-poll (design
 * notes, D20): raised by [Suspendo.enqueueAndAwait] /
 * [Suspendo.enqueueAndAwaitOrNull] the moment [QueueJournal.getQueueItem]
 * returns `null` for an item this call enqueued or dedup-matched. An awaited
 * item provably existed when the call started, so a missing row during the
 * await is always a prune — "vanished after seen" — and surfaces as this
 * exception immediately, never as a spin until the timeout.
 *
 * `null` stays reserved for the timeout: [Suspendo.enqueueAndAwaitOrNull]
 * returns `null` **only** when its deadline elapsed without a terminal
 * outcome (the D17/D18 convention), exactly as before.
 */
public class QueueItemPrunedException(
    public val itemId: QueueItemId,
    public val queueName: String,
) : SuspendoException(
    "queue item $itemId on '$queueName' was pruned while its terminal state was being awaited; " +
        "an awaited item provably existed, so a missing row mid-await is always a retention prune (D20)",
)
