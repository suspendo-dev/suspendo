package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Duration

/**
 * Unit tests for [Suspendo.prune] / [Suspendo.countPrunable] (design notes,
 * D20; issue #119): fail-fast posture on journals without the capability,
 * argument validation, and delegation with the default batch size. The prune
 * protocol itself is pinned per backend by the shared
 * `AbstractRetentionJournalContract` in suspendo-test.
 */
class SuspendoRetentionSpec : FunSpec({

    test("prune and countPrunable fail fast on a journal without RetentionOps") {
        val bareJournal = object : Journal {
            override suspend fun lookup(ref: StepRef): StepOutcome? = null
            override suspend fun markRunning(ref: StepRef) = Unit
            override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
            override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
            override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
        }
        shouldThrow<UnsupportedOperationException> {
            Suspendo.prune(bareJournal, Duration.ofHours(1))
        }
        shouldThrow<UnsupportedOperationException> {
            Suspendo.countPrunable(bareJournal, Duration.ofHours(1))
        }
    }

    test("arguments are validated: negative retention and non-positive batchSize are refused") {
        val journal = FakeRetentionJournal()
        shouldThrow<IllegalArgumentException> { Suspendo.prune(journal, Duration.ofHours(-1)) }
        shouldThrow<IllegalArgumentException> { Suspendo.prune(journal, Duration.ofHours(1), batchSize = 0) }
        shouldThrow<IllegalArgumentException> { Suspendo.prune(journal, Duration.ofHours(1), batchSize = -2) }
        shouldThrow<IllegalArgumentException> { Suspendo.countPrunable(journal, Duration.ofMillis(-5)) }
    }

    test("prune delegates to the capability; the default batch size is 100") {
        val journal = FakeRetentionJournal()

        Suspendo.countPrunable(journal, Duration.ofHours(1)) shouldBe 7

        val result = Suspendo.prune(journal, Duration.ofHours(1))

        result shouldBe PruneResult(
            prunedRuns = 3,
            stepsDeleted = 30,
            timersDeleted = 3,
            signalsDeleted = 0,
            signalWaitsDeleted = 0,
            sideEffectsDeleted = 0,
            queueItemsDeleted = 0,
            eventsDeleted = 0,
        )
        journal.lastRetention shouldBe Duration.ofHours(1)
        journal.lastBatchSize shouldBe DEFAULT_PRUNE_BATCH_SIZE
    }
})

/**
 * Minimal fake carrying the [RetentionOps] capability: records the last call's
 * arguments so the entry point's delegation and defaults are observable.
 */
private class FakeRetentionJournal : Journal, RetentionOps {
    var lastRetention: Duration? = null
    var lastBatchSize: Int? = null

    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
    override suspend fun countPrunable(retention: Duration): Int {
        lastRetention = retention
        return 7
    }

    override suspend fun prune(retention: Duration, batchSize: Int): PruneResult {
        lastRetention = retention
        lastBatchSize = batchSize
        return PruneResult(
            prunedRuns = 3,
            stepsDeleted = 30,
            timersDeleted = 3,
            signalsDeleted = 0,
            signalWaitsDeleted = 0,
            sideEffectsDeleted = 0,
            queueItemsDeleted = 0,
            eventsDeleted = 0,
        )
    }
}
