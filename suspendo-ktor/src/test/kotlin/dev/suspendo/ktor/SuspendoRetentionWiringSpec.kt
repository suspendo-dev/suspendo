package dev.suspendo.ktor

import dev.suspendo.core.Journal
import dev.suspendo.core.PruneResult
import dev.suspendo.core.RetentionOps
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowHeaderTouch
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.application.install
import io.ktor.server.testing.TestApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** A journal with no optional capabilities — the fail-fast case for the block (no `RetentionOps`). */
private class BareJournal : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}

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
 * The `retention { ... }` block wiring (issue #120): fail-fast validation at
 * install, the drain-aware scheduled prune loop draining a backlog in bounded
 * batches, a failing prune isolated and retried on the next tick, and the
 * loop's job cancelled before the worker drain on shutdown.
 */
class SuspendoRetentionWiringSpec : FunSpec({

    test("enabling the block without a retention duration fails fast (D20: no default retention)") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = InMemoryJournal()
                    retention { batchSize = 10 }
                }
            }
        }
        try {
            val cause = shouldThrow<IllegalStateException> { runBlocking { app.start() } }
            cause.message shouldContain "no default retention"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("non-positive retention, batchSize, or pruneInterval fails fast") {
        fun appWith(configure: RetentionConfig.() -> Unit): TestApplication = TestApplication {
            application {
                install(Suspendo) {
                    journal = InMemoryJournal()
                    retention(configure)
                }
            }
        }

        val zeroRetention = appWith { retention = 0.hours }
        try {
            shouldThrow<IllegalArgumentException> { runBlocking { zeroRetention.start() } }
        } finally {
            runBlocking { zeroRetention.stop() }
        }

        val negativeRetention = appWith { retention = (-1).hours }
        try {
            shouldThrow<IllegalArgumentException> { runBlocking { negativeRetention.start() } }
        } finally {
            runBlocking { negativeRetention.stop() }
        }

        val zeroBatch = appWith { retention = 1.hours; batchSize = 0 }
        try {
            shouldThrow<IllegalArgumentException> { runBlocking { zeroBatch.start() } }
        } finally {
            runBlocking { zeroBatch.stop() }
        }

        val zeroInterval = appWith { retention = 1.hours; pruneInterval = 0.seconds }
        try {
            shouldThrow<IllegalArgumentException> { runBlocking { zeroInterval.start() } }
        } finally {
            runBlocking { zeroInterval.stop() }
        }
    }

    test("enabling the block on a journal without RetentionOps fails fast at install") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = BareJournal()
                    retention { retention = 7.hours }
                }
            }
        }
        try {
            val cause = shouldThrow<IllegalStateException> { runBlocking { app.start() } }
            cause.message shouldContain "RetentionOps"
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the scheduled loop drains a backlog in bounded batches") {
        val clock = VirtualClock()
        val journal = InMemoryJournal(clock = clock)
        runBlocking {
            repeat(5) { index -> journal.markWorkflowCompleted(WorkflowId("wf-$index")) }
            clock.advanceBy(Duration.ofHours(2))
        }

        val app = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = journal
                    retention {
                        retention = 1.hours
                        batchSize = 2 // one tick needs three batches: 2 + 2 + 1
                        pruneInterval = 100.milliseconds
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }
            val job = app.application.attributes[SuspendoRetentionPrunerJobKey]
            runBlocking {
                withTimeout(10.seconds) {
                    while (journal.countPrunable(Duration.ofHours(1)) > 0) delay(20)
                }
            }
            job.isActive shouldBe true // the loop keeps running after the backlog drained
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("a failing prune is isolated and retried on the next tick") {
        val clock = VirtualClock()
        val delegate = InMemoryJournal(clock = clock)
        val journal = FlakyPruneJournal(delegate, failures = 2)
        runBlocking {
            repeat(3) { index -> delegate.markWorkflowCompleted(WorkflowId("wf-$index")) }
            clock.advanceBy(Duration.ofHours(2))
        }

        val app = TestApplication {
            application {
                install(Suspendo) {
                    this.journal = journal
                    retention {
                        retention = 1.hours
                        pruneInterval = 100.milliseconds
                    }
                }
            }
        }
        try {
            runBlocking { app.start() }
            val job = app.application.attributes[SuspendoRetentionPrunerJobKey]
            runBlocking {
                withTimeout(10.seconds) {
                    while (delegate.countPrunable(Duration.ofHours(1)) > 0) delay(20)
                }
            }
            job.isActive shouldBe true // the failures never killed the loop
        } finally {
            runBlocking { app.stop() }
        }
    }

    test("the prune loop job is cancelled on shutdown and absent without the block") {
        val app = TestApplication {
            application {
                install(Suspendo) {
                    journal = InMemoryJournal()
                    retention { retention = 7.hours }
                }
            }
        }
        val application = app.application // keep the reference: stop() unloads the instance
        try {
            application.attributes.getOrNull(SuspendoRetentionPrunerJobKey) shouldBe null
            runBlocking { app.start() }
            val job = application.attributes[SuspendoRetentionPrunerJobKey]
            job.isActive shouldBe true
            runBlocking { app.stop() }
            job.isCancelled shouldBe true
        } finally {
            runBlocking { app.stop() }
        }

        val bare = TestApplication { application { install(Suspendo) { journal = InMemoryJournal() } } }
        try {
            runBlocking { bare.start() }
            bare.application.attributes.getOrNull(SuspendoRetentionPrunerJobKey) shouldBe null
        } finally {
            runBlocking { bare.stop() }
        }
    }
})
