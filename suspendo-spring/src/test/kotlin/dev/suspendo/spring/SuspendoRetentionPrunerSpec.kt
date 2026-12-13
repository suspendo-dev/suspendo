package dev.suspendo.spring

import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Duration as KotlinDuration

private val RETENTION: Duration = Duration.ofHours(1)

/**
 * A journal whose first [RetentionOps.prune] calls fail — the scheduled loop's
 * failure-isolation case: a failing prune must be logged, never kill the loop,
 * and the backlog must drain on a later tick once the journal recovers.
 */
private class FlakyPruneJournal(private val delegate: InMemoryJournal, failures: Int) :
    Journal by delegate, RetentionOps {

    private val remainingFailures = AtomicInteger(failures)

    override suspend fun countPrunable(retention: Duration): Int = delegate.countPrunable(retention)

    override suspend fun prune(retention: Duration, batchSize: Int): PruneResult {
        if (remainingFailures.decrementAndGet() >= 0) error("simulated prune failure")
        return delegate.prune(retention, batchSize)
    }
}

/**
 * The Spring-hosted scheduled retention pruner (issue #120, D20): fail-fast
 * validation at construction, the bounded-batch drain loop, a failing prune
 * isolated and retried on the next tick, prune listeners invoked per batch with
 * a failing listener isolated, and the [SuspendoLifecycle] hosting contract —
 * started with the context, cancelled before the worker drain.
 */
class SuspendoRetentionPrunerSpec : FunSpec({

    /** Mirrors the poller scope [SuspendoLifecycle] builds. */
    fun prunerScope(): CoroutineScope = CoroutineScope(
        SupervisorJob() +
            CoroutineName("suspendo-retention-pruner-spec") +
            CoroutineExceptionHandler { _, _ -> /* failing prunes are logged by the pruner itself */ },
    )

    fun seedPrunableRuns(journal: InMemoryJournal, clock: VirtualClock, count: Int) {
        runBlocking {
            repeat(count) { index ->
                journal.complete(StepRef(WorkflowId("wf-$index"), "charge"), StepOutcome.Completed(index.toString()))
                journal.markWorkflowCompleted(WorkflowId("wf-$index"))
            }
            clock.advanceBy(Duration.ofHours(2))
        }
    }

    test("non-positive retention, batchSize, or pruneInterval fails fast at construction") {
        shouldThrow<IllegalArgumentException> {
            SuspendoRetentionPruner(FakeJournal(), retention = Duration.ZERO)
        }.message shouldContain "`retention` must be positive"

        shouldThrow<IllegalArgumentException> {
            SuspendoRetentionPruner(InMemoryJournal(), retention = RETENTION, batchSize = 0)
        }.message shouldContain "`batchSize` must be positive"

        shouldThrow<IllegalArgumentException> {
            SuspendoRetentionPruner(InMemoryJournal(), retention = RETENTION, pruneInterval = Duration.ZERO)
        }.message shouldContain "`pruneInterval` must be positive"
    }

    test("a journal without RetentionOps fails fast at construction") {
        val failure = shouldThrow<IllegalStateException> {
            SuspendoRetentionPruner(FakeJournal(), retention = RETENTION)
        }
        failure.message shouldContain "dev.suspendo.core.RetentionOps"
        failure.message shouldContain "FakeJournal"
    }

    test("the loop drains a backlog in bounded batches and keeps running") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock, count = 5)

        val pruner = SuspendoRetentionPruner(
            journal = journal,
            retention = RETENTION,
            batchSize = 2, // one tick needs three batches: 2 + 2 + 1
            pruneInterval = Duration.ofMillis(50),
        )
        val scope = prunerScope()
        try {
            val job = pruner.start(scope)
            runBlocking {
                withTimeout(10.seconds) {
                    while (journal.countPrunable(RETENTION) > 0) delay(20)
                }
            }
            job.isActive shouldBe true // the loop keeps running after the backlog drained
        } finally {
            scope.cancel()
        }
    }

    test("a failing prune is isolated and retried on the next tick") {
        val clock = VirtualClock()
        val delegate = InMemoryJournal(clock = clock)
        val journal = FlakyPruneJournal(delegate, failures = 2)
        seedPrunableRuns(delegate, clock, count = 3)

        val pruner = SuspendoRetentionPruner(
            journal = journal,
            retention = RETENTION,
            pruneInterval = Duration.ofMillis(50),
        )
        val scope = prunerScope()
        try {
            val job = pruner.start(scope)
            runBlocking {
                withTimeout(10.seconds) {
                    while (delegate.countPrunable(RETENTION) > 0) delay(20)
                }
            }
            job.isActive shouldBe true // the failures never killed the loop
        } finally {
            scope.cancel()
        }
    }

    test("listeners see every prune batch; a failing listener is isolated") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        seedPrunableRuns(journal, clock, count = 3)

        val results = CopyOnWriteArrayList<PruneResult>()
        val pruner = SuspendoRetentionPruner(
            journal = journal,
            retention = RETENTION,
            batchSize = 2, // two batches: 2 + 1
            pruneInterval = Duration.ofMillis(50),
            listeners = listOf(
                SuspendoPruneListener { error("listener failure must never stop pruning") },
                SuspendoPruneListener { result -> results.add(result) },
            ),
        )
        val scope = prunerScope()
        try {
            pruner.start(scope)
            runBlocking {
                withTimeout(10.seconds) {
                    // wait for the recordings, not for the empty journal: a prune
                    // commit can be observed before its listeners have run
                    while (results.size < 2) delay(20)
                }
            }
        } finally {
            scope.cancel()
        }
        // one result per successful batch: 2 runs then 1 run
        results.map { it.prunedRuns } shouldBe listOf(2, 1)
    }

    test("SuspendoLifecycle starts the pruner with the context and cancels it before the drain") {
        val journal = InMemoryJournal()
        val pruner = SuspendoRetentionPruner(journal, retention = RETENTION)
        val lifecycle = SuspendoLifecycle(
            journal = journal,
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
            pollers = SuspendoPollers(retentionPruner = pruner),
        )

        lifecycle.start()
        lifecycle.retentionPrunerJob?.isActive shouldBe true
        lifecycle.stop()
        lifecycle.retentionPrunerJob?.isCancelled shouldBe true

        // without a configured pruner nothing is scheduled
        val bare = SuspendoLifecycle(
            journal = journal,
            settings = SuspendoSettings(workers = 1, drainTimeoutMillis = 1000),
        )
        bare.start()
        bare.retentionPrunerJob shouldBe null
        bare.stop()
    }

    test("kotlin.time.Duration secondary constructor delegates and refuses non-finite durations") {
        val journal = InMemoryJournal()
        val withDefaultInterval = SuspendoRetentionPruner(journal, retention = 24.hours)
        withDefaultInterval.retention shouldBe Duration.ofHours(24)
        withDefaultInterval.pruneInterval shouldBe Duration.ofMinutes(5)

        val withExplicitInterval = SuspendoRetentionPruner(journal, 2.hours, batchSize = 50, pruneInterval = 30.seconds)
        withExplicitInterval.retention shouldBe Duration.ofHours(2)
        withExplicitInterval.batchSize shouldBe 50
        withExplicitInterval.pruneInterval shouldBe Duration.ofSeconds(30)

        shouldThrow<IllegalArgumentException> {
            SuspendoRetentionPruner(journal, retention = KotlinDuration.ZERO)
        }.message shouldContain "`retention` must be positive"
        for (inf in listOf(KotlinDuration.INFINITE, -KotlinDuration.INFINITE)) {
            shouldThrow<IllegalArgumentException> {
                SuspendoRetentionPruner(journal, retention = inf)
            }.message shouldBe "retention must be finite, got $inf"
            shouldThrow<IllegalArgumentException> {
                SuspendoRetentionPruner(journal, retention = 1.hours, pruneInterval = inf)
            }.message shouldBe "pruneInterval must be finite, got $inf"
        }
    }
})
