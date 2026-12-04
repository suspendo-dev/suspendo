package dev.suspendo.core

/**
 * Typed failure of an update reply poll whose update row vanished mid-poll
 * (design notes, D20): raised by [UpdateHandle.reply] / its overloads the
 * moment [UpdateJournal.lookupUpdateReply] answers
 * [UpdateReplyLookup.Missing]. A polled update provably existed — the caller
 * only ever holds a handle produced by [SendUpdateResult.Accepted] /
 * [SendUpdateResult.Duplicate] — so a missing row during the poll is always a
 * retention prune — "vanished after seen" — and surfaces as this exception
 * immediately, never as a spin until the timeout.
 *
 * `null` stays reserved for the timeout: [UpdateHandle.reply] returns `null`
 * **only** when its deadline elapsed without a reply (the D17/D18 convention),
 * exactly as before.
 */
public class UpdateReplyPrunedException(
    public val updateId: Long,
) : SuspendoException(
    "update $updateId was pruned while its reply was being polled; a polled update provably existed, " +
        "so a missing row mid-poll is always a retention prune (D20)",
)
