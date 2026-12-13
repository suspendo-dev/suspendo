package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.microseconds
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

private val INFINITIES = listOf(KotlinDuration.INFINITE, -KotlinDuration.INFINITE)

/** Records [claimNextItem] arguments and counts scans across all four pollers in virtual time. */
private class RecordingPollerJournal(delegate: InMemoryJournal = InMemoryJournal()) :
    FakeQueueJournal(), ScheduleJournal by delegate, SignalJournal by delegate {
    val claims = mutableListOf<String>()
    var scheduleScans = 0
    var signalScans = 0
    var timerScans = 0

    override suspend fun claimNextItem(
        queueName: String,
        maxConcurrency: Int,
        workerId: String,
        leaseDuration: Duration,
        maxLaunchesPerSecond: Int?,
    ): QueueItemRecord? = null.also { claims += "$queueName/$maxConcurrency/$workerId/$leaseDuration/$maxLaunchesPerSecond" }

    override suspend fun claimDueSchedule(now: Instant): ClaimedSchedule? = null.also { scheduleScans++ }

    override suspend fun pollDueSignalWaits(now: Instant): List<SignalWaitRecord> = emptyList<SignalWaitRecord>().also { signalScans++ }

    override suspend fun pollDueTimers(now: Instant): List<TimerRecord> = emptyList<TimerRecord>().also { timerScans++ }
}

/**
 * `kotlin.time.Duration` secondary constructors, reified factories, and `QueueJournal.claimNextItem`
 * twin in `suspendo-core` (design notes, D23 part 1; issue #253): pins conversion and delegation,
 * virtual-time scan intervals, unchanged binding of existing `java.time` shapes, and upfront
 * `Duration.INFINITE` / `-Duration.INFINITE` refusal on every duration parameter.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KotlinDurationConstructorsSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val str = serializer<String>()
    val noopHandler: suspend WorkflowContext.(String) -> Unit = {}

    fun TestCoroutineScheduler.stepBy(delta: KotlinDuration) {
        advanceTimeBy(delta)
        runCurrent()
    }

    test("QueueSpec class and reified factory twins convert and delegate, and java.time shapes still bind") {
        val byRetry = QueueSpec("q", 2, retryDelay = 5.seconds, serializer = str, handler = noopHandler)
        byRetry.retryDelay shouldBe Duration.ofSeconds(5)
        byRetry.yieldRetryDelay shouldBe DEFAULT_YIELD_RETRY_DELAY

        val byBoth = QueueSpec(
            "q", 2, maxFailures = 3, retryDelay = 2500.milliseconds, maxLaunchesPerSecond = 10,
            yieldRetryDelay = 1500.microseconds, serializer = str, handler = noopHandler,
        )
        byBoth.retryDelay shouldBe Duration.ofMillis(2500)
        byBoth.yieldRetryDelay shouldBe Duration.ofNanos(1_500_000)

        val byYield = QueueSpec("q", 2, yieldRetryDelay = 200.milliseconds, serializer = str, handler = noopHandler)
        byYield.retryDelay shouldBe Duration.ofSeconds(1)
        byYield.yieldRetryDelay shouldBe Duration.ofMillis(200)

        QueueSpec<String>("q", 1, retryDelay = 4.seconds) {}.let {
            it.retryDelay shouldBe Duration.ofSeconds(4)
            it.yieldRetryDelay shouldBe DEFAULT_YIELD_RETRY_DELAY
        }
        QueueSpec<String>("q", 1, yieldRetryDelay = 300.milliseconds) {}.let {
            it.retryDelay shouldBe Duration.ofSeconds(1)
            it.yieldRetryDelay shouldBe Duration.ofMillis(300)
        }

        // Existing java.time shapes stay unambiguous
        QueueSpec<String>("q", 1) {}.retryDelay shouldBe Duration.ofSeconds(1)
        QueueSpec("q", 1, serializer = str, handler = noopHandler).yieldRetryDelay shouldBe DEFAULT_YIELD_RETRY_DELAY
        QueueSpec<String>("q", 1, retryDelay = Duration.ofSeconds(9)) {}.retryDelay shouldBe Duration.ofSeconds(9)
        QueueSpec<String>("q", 1, yieldRetryDelay = Duration.ofSeconds(3)) {}.yieldRetryDelay shouldBe Duration.ofSeconds(3)

        shouldThrowExactly<IllegalArgumentException> { QueueSpec<String>("q", 1, retryDelay = (-1).seconds) {} }
            .message shouldBe "retryDelay must not be negative, got PT-1S"
        shouldThrowExactly<IllegalArgumentException> { QueueSpec<String>("q", 1, yieldRetryDelay = KotlinDuration.ZERO) {} }
            .message shouldBe "yieldRetryDelay must be strictly positive, got PT0S"
    }

    test("QueueJournal.claimNextItem twin delegates via the interface, and java.time still binds") {
        val journal = RecordingPollerJournal()
        val queues: QueueJournal = journal
        queues.claimNextItem("emails", 3, "w-1", 45.seconds)
        queues.claimNextItem("emails", 3, "w-2", 500.milliseconds, maxLaunchesPerSecond = 8)
        queues.claimNextItem("emails", 3, "w-3", Duration.ofSeconds(15), maxLaunchesPerSecond = 2)
        journal.claims shouldBe listOf("emails/3/w-1/PT45S/null", "emails/3/w-2/PT0.5S/8", "emails/3/w-3/PT15S/2")
    }

    test("QueuePoller secondary constructors delegate leaseDuration and scanInterval, and java.time still binds") {
        val spec = QueueSpec<String>("emails", 1) {}
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        try {
            val journal = RecordingPollerJournal()
            val job1 = QueuePoller(journal, listOf(spec), leaseDuration = 45.seconds).start(scope)
            scheduler.runCurrent()
            journal.claims.single().endsWith("/PT45S/null") shouldBe true
            scheduler.stepBy(199.milliseconds)
            journal.claims.size shouldBe 1
            scheduler.stepBy(1.milliseconds)
            journal.claims.size shouldBe 2 // default scanInterval = 200 ms
            job1.cancel(); scheduler.runCurrent()

            journal.claims.clear()
            val job2 = QueuePoller(journal, listOf(spec), "w-a", 12.seconds, VirtualClock(start), 50.milliseconds).start(scope)
            scheduler.runCurrent(); scheduler.stepBy(50.milliseconds)
            journal.claims shouldBe listOf("emails/1/w-a/PT12S/null", "emails/1/w-a/PT12S/null")
            job2.cancel(); scheduler.runCurrent()

            journal.claims.clear()
            QueuePoller(journal, listOf(spec), scanInterval = 50.milliseconds).pollOnce()
            journal.claims.single().endsWith("/PT30S/null") shouldBe true // default leaseDuration = 30 s
            journal.claims.clear()
            val job3 = QueuePoller(journal, listOf(spec), "w-b", VirtualClock(start), 50.milliseconds).start(scope)
            scheduler.runCurrent(); scheduler.stepBy(50.milliseconds)
            journal.claims shouldBe listOf("emails/1/w-b/PT30S/null", "emails/1/w-b/PT30S/null")
            job3.cancel(); scheduler.runCurrent()

            QueuePoller(journal, listOf(spec)).pollOnce()
            QueuePoller(journal, listOf(spec), leaseDuration = Duration.ofSeconds(10)).pollOnce()
            QueuePoller(journal, listOf(spec), scanInterval = Duration.ofMillis(100)).pollOnce()
            shouldThrowExactly<IllegalArgumentException> { QueuePoller(journal, listOf(spec), leaseDuration = KotlinDuration.ZERO) }
                .message shouldBe "leaseDuration must be positive, got PT0S"
            shouldThrowExactly<IllegalArgumentException> { QueuePoller(journal, listOf(spec), scanInterval = (-1).seconds) }
                .message shouldBe "scanInterval must be positive, got PT-1S"
        } finally {
            scope.cancel()
        }
    }

    test("SchedulePoller, SignalPoller, and TimerPoller twins run on scanInterval, and java.time still binds") {
        val scheduler = TestCoroutineScheduler()
        val scope = CoroutineScope(StandardTestDispatcher(scheduler))
        try {
            val journal = RecordingPollerJournal()
            val clock = VirtualClock(start)

            SchedulePoller(journal, scanInterval = 50.milliseconds, handlers = emptyMap()).pollOnce()
            val schedJob = SchedulePoller(journal, clock, 50.milliseconds, emptyMap()).start(scope)
            scheduler.runCurrent(); scheduler.stepBy(50.milliseconds)
            journal.scheduleScans shouldBe 3
            schedJob.cancel(); scheduler.runCurrent()

            SignalPoller(journal, scanInterval = 50.milliseconds) {}.pollOnce()
            val sigJob = SignalPoller(journal, clock, 50.milliseconds) {}.start(scope)
            scheduler.runCurrent(); scheduler.stepBy(50.milliseconds)
            journal.signalScans shouldBe 3
            sigJob.cancel(); scheduler.runCurrent()

            val timerJob = TimerPoller(journal, clock, 50.milliseconds) {}.start(scope)
            scheduler.runCurrent(); scheduler.stepBy(50.milliseconds)
            journal.timerScans shouldBe 2
            timerJob.cancel(); scheduler.runCurrent()

            SchedulePoller(journal, handlers = emptyMap()).pollOnce()
            SchedulePoller(journal, scanInterval = Duration.ofSeconds(2), handlers = emptyMap()).pollOnce()
            SignalPoller(journal) {}.pollOnce()
            SignalPoller(journal, scanInterval = Duration.ofSeconds(2)) {}.pollOnce()
            TimerPoller(journal, clock, Duration.ofSeconds(2)) {}.pollOnce()
            shouldThrowExactly<IllegalArgumentException> {
                SchedulePoller(journal, scanInterval = KotlinDuration.ZERO, handlers = emptyMap())
            }.message shouldBe "scanInterval must be positive, got PT0S"
            shouldThrowExactly<IllegalArgumentException> { SignalPoller(journal, scanInterval = (-1).seconds) {} }
                .message shouldBe "scanInterval must be positive, got PT-1S"
        } finally {
            scope.cancel()
        }
    }

    test("BackfillBounds and FireOnceLatest twins convert and delegate, and java.time shapes still bind") {
        BackfillBounds(7.days) shouldBe BackfillBounds(Duration.ofDays(7), BackfillBounds.DEFAULT_MAX_TICKS)
        BackfillBounds(90.minutes + 1500.microseconds, maxTicks = 50) shouldBe
            BackfillBounds(Duration.ofMinutes(90).plusNanos(1_500_000), 50)
        MissedRunPolicy.FireOnceLatest(30.minutes) shouldBe MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(30))

        BackfillBounds() shouldBe BackfillBounds.DEFAULT
        BackfillBounds(maxTicks = 10) shouldBe BackfillBounds(BackfillBounds.DEFAULT_MAX_WINDOW, 10)
        BackfillBounds(Duration.ofDays(5)) shouldBe BackfillBounds(Duration.ofDays(5), BackfillBounds.DEFAULT_MAX_TICKS)
        MissedRunPolicy.FireOnceLatest(Duration.ofMinutes(15)).catchupWindow shouldBe Duration.ofMinutes(15)

        shouldThrowExactly<IllegalArgumentException> { BackfillBounds(KotlinDuration.ZERO) }
            .message shouldBe "maxWindow must be positive, got PT0S"
        shouldThrowExactly<IllegalArgumentException> { MissedRunPolicy.FireOnceLatest((-1).minutes) }
            .message shouldBe "catchupWindow must be positive, got PT-1M"
    }

    test("every constructor, factory, and claimNextItem twin rejects INFINITE and -INFINITE upfront") {
        val journal = RecordingPollerJournal()
        val clock = VirtualClock(start)
        val spec = QueueSpec<String>("emails", 1) {}
        for (inf in INFINITIES) {
            val cases: List<Pair<String, suspend () -> Any?>> = listOf(
                "retryDelay" to { QueueSpec("q", 1, retryDelay = inf, serializer = str, handler = noopHandler) },
                "yieldRetryDelay" to {
                    QueueSpec("q", 1, retryDelay = 1.seconds, yieldRetryDelay = inf, serializer = str, handler = noopHandler)
                },
                "yieldRetryDelay" to { QueueSpec("q", 1, yieldRetryDelay = inf, serializer = str, handler = noopHandler) },
                "retryDelay" to { QueueSpec<String>("q", 1, retryDelay = inf) {} },
                "yieldRetryDelay" to { QueueSpec<String>("q", 1, retryDelay = 1.seconds, yieldRetryDelay = inf) {} },
                "yieldRetryDelay" to { QueueSpec<String>("q", 1, yieldRetryDelay = inf) {} },
                "leaseDuration" to { journal.claimNextItem("emails", 1, "w", leaseDuration = inf) },
                "leaseDuration" to { QueuePoller(journal, listOf(spec), leaseDuration = inf) },
                "scanInterval" to { QueuePoller(journal, listOf(spec), leaseDuration = 1.seconds, scanInterval = inf) },
                "scanInterval" to { QueuePoller(journal, listOf(spec), scanInterval = inf) },
                "scanInterval" to { SchedulePoller(journal, scanInterval = inf, handlers = emptyMap()) },
                "scanInterval" to { SignalPoller(journal, scanInterval = inf) {} },
                "scanInterval" to { TimerPoller(journal, clock, scanInterval = inf) {} },
                "maxWindow" to { BackfillBounds(maxWindow = inf) },
                "catchupWindow" to { MissedRunPolicy.FireOnceLatest(inf) },
            )
            for ((parameter, call) in cases) {
                shouldThrowExactly<IllegalArgumentException> { call() }.message shouldBe "$parameter must be finite, got $inf"
            }
            journal.claims shouldBe emptyList()
        }
    }
})
