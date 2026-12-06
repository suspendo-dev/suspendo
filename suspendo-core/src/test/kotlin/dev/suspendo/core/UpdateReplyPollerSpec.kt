package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant

/**
 * The update-side poller contract (design notes, D20 question 5; issue #139):
 * [UpdateHandle.reply] over the widened [UpdateReplyLookup] lookup, fully
 * deterministic through the injected [Clock] and delay functor — no real sleeps:
 *
 * - a reply row pruned **before** the poller ever observes a record raises
 *   [UpdateReplyPrunedException] immediately — vanished after seen: an accepted
 *   update provably existed, so `Missing` is always a retention prune;
 * - a row pruned mid-poll raises too, never spinning until the caller bound;
 * - timeout still returns `null` — `null` stays reserved for the timeout;
 * - a replied update still returns the decoded payload;
 * - an awaiting update keeps polling until the reply lands.
 */
class UpdateReplyPollerSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val wfId = WorkflowId("order-1")

    test("a reply row pruned before the first observed record raises UpdateReplyPrunedException (vanished after seen)") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        // the retention prune lands before the poller ever sees a record — D20 settles
        // this as Missing: the accepted update provably existed
        val vanishing = VanishingUpdateJournal(journal).apply { pruneReplyRow = true }
        val handle = UpdateHandle(sent.updateId, vanishing)

        var ticks = 0
        val thrown = shouldThrowExactly<UpdateReplyPrunedException> {
            handle.reply(
                Duration.ofHours(1),
                serializer<String>(),
                pollInterval = Duration.ofMillis(10),
                clock = clock,
                delayFn = { ticks++ },
            )
        }

        thrown.updateId shouldBe sent.updateId
        ticks shouldBe 0 // vanished on the very first read: no spin, no timeout wait
        clock.now() shouldBe start // the typed failure beats the deadline, never reached
    }

    test("a reply row pruned mid-poll raises instead of spinning until the timeout") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        val vanishing = VanishingUpdateJournal(journal)
        val handle = UpdateHandle(sent.updateId, vanishing)

        var ticks = 0
        val thrown = shouldThrowExactly<UpdateReplyPrunedException> {
            handle.reply(
                Duration.ofHours(1),
                serializer<String>(),
                pollInterval = Duration.ofMillis(10),
                clock = clock,
                delayFn = {
                    ticks++
                    vanishing.pruneReplyRow = true // the prune lands between two polls
                },
            )
        }

        thrown.updateId shouldBe sent.updateId
        ticks shouldBe 1 // one paced await, then the second read sees the vanished row
    }

    test("timeout still returns null while the row exists (null stays reserved for timeout)") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()

        var ticks = 0
        val result = UpdateHandle(sent.updateId, journal).reply(
            Duration.ofSeconds(1),
            serializer<String>(),
            pollInterval = Duration.ofMillis(100),
            clock = clock,
            delayFn = {
                ticks++
                clock.advanceBy(it)
            },
        )

        result.shouldBeNull()
        journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting // row exists, just no reply
        clock.now() shouldBe start.plus(Duration.ofSeconds(1)) // exactly the deadline, paced polls
        ticks shouldBe 10
    }

    test("a replied update still returns the decoded payload") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        journal.resolveOrRegisterWait(SignalWaitRef(wfId, "approve"), "approve", deadline = null, now = start)
        journal.recordUpdateReply(wfId, "approve", "\"acked\"") shouldBe UpdateReplyStatus.RECORDED
        journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>()

        UpdateHandle(sent.updateId, journal).reply(
            Duration.ofSeconds(1),
            serializer<String>(),
            clock = clock,
            delayFn = {},
        ) shouldBe "acked"
    }

    test("an awaiting update keeps polling until the reply lands") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        journal.resolveOrRegisterWait(SignalWaitRef(wfId, "approve"), "approve", deadline = null, now = start)
        journal.lookupUpdateReply(sent.updateId) shouldBe UpdateReplyLookup.Awaiting

        val payload = UpdateHandle(sent.updateId, journal).reply(
            Duration.ofSeconds(30),
            serializer<String>(),
            pollInterval = Duration.ofMillis(100),
            clock = clock,
            delayFn = {
                // the workflow's reply lands between the first and second poll
                journal.recordUpdateReply(wfId, "approve", "\"acked\"")
                clock.advanceBy(it)
            },
        )

        payload shouldBe "acked"
        clock.now() shouldBe start.plus(Duration.ofMillis(100)) // one wait tick, resolved on the second poll
    }
})

/**
 * Poll-time prune seam: everything delegates to the real [InMemoryJournal] except
 * [lookupUpdateReply], which answers [UpdateReplyLookup.Missing] once
 * [pruneReplyRow] is set — the "retention deleted the row mid-poll" case.
 */
private class VanishingUpdateJournal(
    private val delegate: InMemoryJournal,
) : UpdateJournal by delegate {

    var pruneReplyRow: Boolean = false

    override suspend fun lookupUpdateReply(updateId: Long): UpdateReplyLookup =
        if (pruneReplyRow) UpdateReplyLookup.Missing else delegate.lookupUpdateReply(updateId)
}
