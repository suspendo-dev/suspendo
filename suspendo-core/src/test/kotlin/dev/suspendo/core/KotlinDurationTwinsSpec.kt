package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.toJavaDuration
import kotlin.time.Duration as KotlinDuration

/** The two non-finite `kotlin.time.Duration` values every twin must refuse. */
private val INFINITIES = listOf(KotlinDuration.INFINITE, -KotlinDuration.INFINITE)

/** One journal carrying both capabilities, recording what reaches their `java.time.Duration` members. */
private class RoutingJournal : FakeQueueJournal(), RetentionOps {
    val routed = mutableListOf<String>()

    override suspend fun retryItem(itemId: QueueItemId, retryDelay: Duration) {
        routed += "retryItem($itemId, $retryDelay)"
    }

    override suspend fun parkItem(itemId: QueueItemId, retryDelay: Duration) {
        routed += "parkItem($itemId, $retryDelay)"
    }

    override suspend fun countPrunable(retention: Duration): Int {
        routed += "countPrunable($retention)"
        return 7
    }

    override suspend fun prune(retention: Duration, batchSize: Int): PruneResult {
        routed += "prune($retention, $batchSize)"
        return PruneResult(3, 30, 3, 0, 0, 0, 0, 0)
    }
}

/** Enqueues one item under [key] on [queue] and returns its id, so the setups stay short. */
private suspend fun FakeQueueJournal.enqueued(queue: String, key: String): QueueItemId =
    Suspendo.enqueue(this, queue, "p", deduplicationKey = key).shouldBeInstanceOf<EnqueueResult.Accepted>().itemId

/**
 * The `kotlin.time.Duration` twins of the public `java.time.Duration` functions and
 * capability members (design notes, D23 part 1; issue #252). Each family test runs the
 * twins and then, on the same setup, the existing `java.time` call shapes: the twins
 * convert and delegate to their `java.time` originals, and the old shapes still compile
 * and bind to them. The two matrix tests refuse the non-finite durations on every twin.
 * Deterministic through the injected [VirtualClock] and delay functors: no real sleeps.
 */
class KotlinDurationTwinsSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val wfId = WorkflowId("wf-1")
    val ten = Duration.ofMillis(10)
    val unit = serializer<Unit>()

    test("delayUntil: the twin converts and delegates, and the java.time shape still binds") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) { delayUntil("remind", 90.minutes + 1500.microseconds) }
        }
        journal.lookupTimer(TimerRef(wfId, "remind")) shouldBe TimerRecord(
            TimerRef(wfId, "remind"), start.plus(Duration.ofMinutes(90)).plusNanos(1_500_000), TimerStatus.SCHEDULED,
        )
        // zero continues immediately without a timer
        Suspendo.workflow(wfId, journal, clock) { delayUntil("zero", KotlinDuration.ZERO) } shouldBe Unit
        journal.lookupTimer(TimerRef(wfId, "zero")) shouldBe null
        // the java.time original still binds, untouched
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(wfId, journal, clock) { delayUntil("classic", Duration.ofHours(1)) }
        }
        journal.lookupTimer(TimerRef(wfId, "classic"))?.dueAt shouldBe start.plus(Duration.ofHours(1))
        // a negative value reaches the java.time original, whose own guard names the converted value
        shouldThrowExactly<IllegalArgumentException> {
            Suspendo.workflow(wfId, journal, clock) { delayUntil("negative", (-1).hours) }
        }.message shouldBe "delayUntil duration must not be negative, was PT-1H"
    }

    test("enqueueAndAwait: the twins delegate with pollInterval required, and the java.time shapes still bind") {
        val journal = FakeQueueJournal()
        journal.completeItem(journal.enqueued("emails", "mail-1"))
        val kotlinItem = journal.enqueued("orders", "order-1")
        val javaItem = journal.enqueued("orders", "order-2")
        val kotlinPaced = mutableListOf<KotlinDuration>()
        val javaPaced = mutableListOf<Duration>() // only the original's suspend (java.time.Duration) -> Unit fills it
        // reified twin: pollInterval is required, so a caller names it
        val result: Unit? = Suspendo.enqueueAndAwait<String, Unit>(
            journal, "emails", "p-2", pollInterval = 10.milliseconds, deduplicationKey = "mail-1",
        )
        result shouldBe Unit
        // explicit-serializer twin: one wait tick paced in kotlin.time.Duration, resolved on the second poll
        Suspendo.enqueueAndAwait(
            journal, "orders", "p-2", serializer<String>(), resultSerializer = unit, deduplicationKey = "order-1",
            pollInterval = 10.milliseconds, delay = { kotlinPaced += it; journal.completeItem(kotlinItem) },
        ) shouldBe Unit
        // the java.time shapes: pollInterval omitted, named, then explicit-serializer with an injected delay
        Suspendo.enqueueAndAwait<String, Unit>(journal, "emails", "p-3", deduplicationKey = "mail-1") shouldBe Unit
        Suspendo.enqueueAndAwait<String, Unit>(journal, "emails", "p-4", pollInterval = ten, deduplicationKey = "mail-1") shouldBe Unit
        Suspendo.enqueueAndAwait(
            journal, "orders", "p-3", serializer<String>(), resultSerializer = unit, deduplicationKey = "order-2",
            pollInterval = ten, delay = { javaPaced += it; journal.completeItem(javaItem) },
        ) shouldBe Unit
        kotlinPaced shouldBe listOf(10.milliseconds)
        javaPaced shouldBe listOf(ten)
    }

    test("enqueueAndAwaitOrNull: the twins delegate and keep the default poll interval, and java.time still binds") {
        val journal = FakeQueueJournal()
        journal.deadLetterItem(journal.enqueued("jobs", "job-1"))
        journal.enqueued("jobs", "never-claimed")
        val clock = VirtualClock(Instant.parse("2026-12-04T00:00:00Z"))
        var ticks = 0
        // reified twin (the required timeout selects it), then the explicit-serializer twin with pollInterval omitted
        shouldThrowExactly<QueueItemFailedException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(journal, "jobs", "p-1", timeout = 5.seconds, deduplicationKey = "job-1")
        }.status shouldBe QueueItemStatus.DEAD
        Suspendo.enqueueAndAwaitOrNull(
            journal, "jobs", "p-2", timeout = 2.seconds, serializer<String>(), resultSerializer = unit,
            clock = clock, delay = { ticks++; clock.advanceBy(it.toJavaDuration()) },
        ).shouldBeNull()
        ticks shouldBe 4 // four 500 ms polls, then the fifth read sees the deadline
        // the java.time shapes: a positional timeout in both forms, on the same journal and clock
        shouldThrowExactly<QueueItemFailedException> {
            Suspendo.enqueueAndAwaitOrNull<String, Unit>(journal, "jobs", "p-3", ten, deduplicationKey = "job-1")
        }.status shouldBe QueueItemStatus.DEAD
        Suspendo.enqueueAndAwaitOrNull(
            journal, "jobs", "p-4", ten, serializer<String>(), resultSerializer = unit,
            clock = clock, delay = { ticks++; clock.advanceBy(it) },
        ).shouldBeNull()
        ticks shouldBe 5 // one default-interval poll is already past the 10 ms timeout
    }

    test("reply: the twins delegate and keep the default poll interval, and the java.time shapes still bind") {
        val journal = InMemoryJournal()
        val sent = Suspendo.sendUpdate(journal, wfId, "approve", "yes").shouldBeInstanceOf<SendUpdateResult.Accepted>()
        journal.resolveOrRegisterWait(SignalWaitRef(wfId, "approve"), "approve", deadline = null, now = start)
        journal.recordUpdateReply(wfId, "approve", "\"acked\"")
        // reified twin: already replied, decoded on the first read
        UpdateHandle(sent.updateId, journal).reply<String>(timeout = 30.seconds) shouldBe "acked"
        // explicit-serializer twin on an update nobody answers: the default interval paces the poll
        val clock = VirtualClock(startAt = start)
        val waiting = Suspendo.sendUpdate(journal, wfId, "confirm", "yes").shouldBeInstanceOf<SendUpdateResult.Accepted>()
        val paced = mutableListOf<KotlinDuration>()
        UpdateHandle(waiting.updateId, journal).reply(
            timeout = 1.seconds, serializer<String>(), clock = clock,
            delayFn = { paced += it; clock.advanceBy(it.toJavaDuration()) },
        ).shouldBeNull()
        paced shouldBe listOf(500.milliseconds, 500.milliseconds)
        // the java.time shapes: a positional timeout in both forms (a zero timeout never waits)
        UpdateHandle(waiting.updateId, journal).reply<String>(Duration.ZERO).shouldBeNull()
        UpdateHandle(waiting.updateId, journal).reply(Duration.ZERO, serializer<String>()).shouldBeNull()
    }

    test("prune, countPrunable, retryItem and parkItem twins delegate, and the java.time shapes still bind") {
        val journal = RoutingJournal()
        // the Suspendo entry points (the default batch size is kept) and the capability twins, reached
        // through the interface types: members, not extensions on the implementation class
        val queues: QueueJournal = journal
        val retention: RetentionOps = journal
        Suspendo.countPrunable(journal, 24.hours) shouldBe 7
        Suspendo.prune(journal, 24.hours).prunedRuns shouldBe 3
        queues.retryItem(QueueItemId(1), 250.milliseconds)
        queues.parkItem(QueueItemId(2), 250.milliseconds)
        retention.countPrunable(24.hours) shouldBe 7
        retention.prune(24.hours, batchSize = 5)
        // the original's own guard answers on the converted value: the java.time code ran
        shouldThrowExactly<IllegalArgumentException> { Suspendo.prune(journal, (-1).hours) }
            .message shouldBe "retention must not be negative, got PT-1H"
        // the java.time shapes, on the same journal
        Suspendo.countPrunable(journal, ten) shouldBe 7
        Suspendo.prune(journal, ten, batchSize = 5)
        queues.retryItem(QueueItemId(3), ten)
        retention.countPrunable(ten)
        journal.routed shouldBe listOf(
            "countPrunable(PT24H)", "prune(PT24H, 100)", "retryItem(1, PT0.25S)", "parkItem(2, PT0.25S)",
            "countPrunable(PT24H)", "prune(PT24H, 5)", "countPrunable(PT0.01S)", "prune(PT0.01S, 5)",
            "retryItem(3, PT0.01S)", "countPrunable(PT0.01S)",
        )
    }

    test("every single-duration twin rejects INFINITE and -INFINITE before any side effect") {
        for (infinite in INFINITIES) {
            val journal = RoutingJournal()
            val calls: List<Pair<String, suspend () -> Any?>> = listOf(
                "duration" to { Suspendo.workflow(wfId, journal, VirtualClock(startAt = start)) { delayUntil("t", infinite) } },
                "pollInterval" to { Suspendo.enqueueAndAwait<String, Unit>(journal, "q", "x", pollInterval = infinite) },
                "pollInterval" to {
                    Suspendo.enqueueAndAwait(journal, "q", "x", serializer<String>(), resultSerializer = unit, pollInterval = infinite)
                },
                "retention" to { Suspendo.prune(journal, infinite) },
                "retention" to { Suspendo.countPrunable(journal, infinite) },
                "retention" to { journal.prune(infinite, batchSize = 5) },
                "retention" to { journal.countPrunable(infinite) },
                "retryDelay" to { journal.retryItem(QueueItemId(1), infinite) },
                "retryDelay" to { journal.parkItem(QueueItemId(1), infinite) },
            )
            for ((parameter, call) in calls) {
                shouldThrow<IllegalArgumentException> { call() }.message shouldBe "$parameter must be finite, got $infinite"
            }
            journal.listQueueItems("q") shouldBe emptyList() // refused before the enqueue side effect
            journal.routed shouldBe emptyList()
        }
    }

    test("every two-duration twin rejects a non-finite timeout or pollInterval before any side effect") {
        for (infinite in INFINITIES) {
            for (knob in listOf("timeout", "pollInterval")) {
                val timeout = if (knob == "timeout") infinite else 1.seconds
                val pollInterval = if (knob == "pollInterval") infinite else 100.milliseconds
                val journal = FakeQueueJournal()
                val handle = UpdateHandle(1, InMemoryJournal()) // no such update: a first poll would read as pruned
                var polls = 0
                val calls: List<Pair<String, suspend () -> Any?>> = listOf(
                    knob to {
                        Suspendo.enqueueAndAwaitOrNull<String, Unit>(journal, "q", "x", timeout = timeout, pollInterval = pollInterval)
                    },
                    knob to {
                        Suspendo.enqueueAndAwaitOrNull(
                            journal, "q", "x", timeout, serializer<String>(), resultSerializer = unit,
                            pollInterval = pollInterval,
                        )
                    },
                    knob to { handle.reply<String>(timeout, pollInterval) },
                    knob to { handle.reply(timeout, serializer<String>(), pollInterval, delayFn = { polls++ }) },
                )
                for ((parameter, call) in calls) {
                    shouldThrow<IllegalArgumentException> { call() }.message shouldBe "$parameter must be finite, got $infinite"
                }
                journal.listQueueItems("q") shouldBe emptyList() // refused before the enqueue side effect
                polls shouldBe 0
            }
        }
    }
})
