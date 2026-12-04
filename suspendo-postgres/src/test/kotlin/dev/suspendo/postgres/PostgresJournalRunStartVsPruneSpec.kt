package dev.suspendo.postgres

import dev.suspendo.core.Journal
import dev.suspendo.core.Suspendo
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.WorkflowContext
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractRetentionJournalContract.Companion.PRUNE_RETENTION
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds

/**
 * The run-start vs prune window (issue **#140** — reproduction only, deliberately
 * **no production change**).
 *
 * `WorkflowContext.step` reads the journal (`lookup`, no lock) and only its
 * first non-completed step writes (`markRunning` — a separate transaction that
 * upserts the step row **and** the run header). `PostgresJournal.prune` (D20)
 * serializes against `AdminWriteOps.retry` via child-locks-before-header-lock
 * plus a terminal `FOR UPDATE` re-check, but nothing serializes a **run
 * start** against a prune: a replay that read a terminal run just before the
 * prune commits is neither a first run nor a continuation.
 *
 * The three orderings, each pinned deterministically with a delegating
 * `Journal` seam (pure coroutine handshakes — no sleeps, no timing races):
 *
 * 1. **The suspected window** — the replay parks between its `lookup`s and its
 *    first `markRunning` while the prune runs to completion. Green today and
 *    asserting the **damaged** state on purpose: the prune succeeds, the
 *    resumed replay resurrects the header as `RUNNING` while its completed
 *    steps stay deleted, and a third replay re-executes a step whose payload
 *    was durably committed in run 1. **When the #140 fix lands this test must
 *    flip** — the losing replay must abort, not continue. (This repository has
 *    no known-failing/pending test convention, so the reproduction is a normal
 *    green test that documents the bug; the fix rewrites these assertions to
 *    the safe outcome.)
 * 2. Prune committed **before** the replay reads anything — the re-run is a
 *    clean first run (D20: a pruned user-chosen id is free).
 * 3. The replay's first write committed **before** the prune starts — the
 *    prune loses, the committed history survives, no double execution.
 */
class PostgresJournalRunStartVsPruneSpec : FunSpec() {

    init {
        if (TestPostgres.available) {
            // Global count assertions (the prune scan has no workflow filter),
            // so every test starts from an empty journal.
            beforeEach { TestPostgres.truncateAll() }

            test("REPRO #140: run start vs prune window — a parked replay loses committed history and the next replay re-executes step a") {
                val j = journal()
                val wf = WorkflowId("repro-140-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                firstRunCompletesAFailsB(j, wf, counts)
                TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                coroutineScope {
                    val parked = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val replay = async {
                        Suspendo.workflow(wf, ParkedAtFirstWrite(j, parked, release), block = abBody(counts))
                    }
                    // Deterministic park: the replay has already looked up a
                    // (Completed — skip) and b (Failed — re-run) and is now
                    // suspended inside markRunning BEFORE any write happened.
                    parked.await()
                    val prune = Suspendo.prune(j, PRUNE_RETENTION, batchSize = 10)
                    prune.prunedRuns shouldBe 1 // the prune wins — nothing stopped it
                    prune.stepsDeleted shouldBe 2 // a (COMPLETED) + b (FAILED): the history the replay still trusts
                    release.complete(Unit)
                    replay.await()
                }

                // The damaged state #140 predicts — every assertion below
                // documents the bug and must flip when the fix lands:
                // the resumed replay re-created the header as live,
                TestPostgres.findWorkflow(wf).shouldNotBeNull().status shouldBe StepStatus.RUNNING.name
                // ...while the step it skipped (its run-1 Completed payload) is gone,
                j.lookup(StepRef(wf, "a")).shouldBeNull()
                TestPostgres.journalRowCount(StepRef(wf, "a")) shouldBe 0
                // ...and only the replay's own write persisted.
                j.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()

                // The one observation that matters: a third replay of the same
                // id, from a fresh engine, re-executes step a — the exact
                // double-execution the journal exists to prevent.
                Suspendo.workflow(wf, j, block = abBody(counts))
                counts.a.get() shouldBe 2
                counts.b.get() shouldBe 2
            }

            test("prune committed before the replay reads anything: the re-run is a clean first run (D20 frees a pruned id)") {
                val j = journal()
                val wf = WorkflowId("prune-first-140-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                firstRunCompletesAFailsB(j, wf, counts)
                TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                Suspendo.prune(j, PRUNE_RETENTION, batchSize = 10).prunedRuns shouldBe 1

                // Started AFTER the prune committed: nothing to replay, the
                // engine runs the body from scratch — a legitimate first run.
                Suspendo.workflow(wf, j, block = abBody(counts))

                counts.a.get() shouldBe 2
                counts.b.get() shouldBe 2
                // The recreated history is consistent: every step the body
                // executed is present under the live header — no amputation.
                TestPostgres.findWorkflow(wf).shouldNotBeNull().status shouldBe StepStatus.RUNNING.name
                j.lookup(StepRef(wf, "a")).shouldBeInstanceOf<StepOutcome.Completed>()
                j.lookup(StepRef(wf, "b")).shouldBeInstanceOf<StepOutcome.Completed>()
            }

            test("replay's first write committed before the prune starts: the prune loses and the committed history survives") {
                val j = journal()
                val wf = WorkflowId("write-first-140-${UUID.randomUUID()}")
                val counts = InvocationCounts()
                firstRunCompletesAFailsB(j, wf, counts)
                TestPostgres.ageWorkflowHeaders(listOf(wf), PRUNE_RETENTION)

                coroutineScope {
                    val firstWriteCommitted = CompletableDeferred<Unit>()
                    val replay = async {
                        Suspendo.workflow(wf, SignalAfterFirstWrite(j, firstWriteCommitted), block = abBody(counts))
                    }
                    // The header is RUNNING again — the run is live before the
                    // prune even looks (the candidate scan reads only terminal
                    // headers; the deeper re-check rollback is the retry-vs-prune
                    // race the retention contract already covers).
                    firstWriteCommitted.await()
                    val prune = Suspendo.prune(j, PRUNE_RETENTION, batchSize = 10)
                    prune.prunedRuns shouldBe 0
                    prune.stepsDeleted shouldBe 0
                    replay.await()
                }

                // The safe outcome: the history the replay depends on survives
                // untouched, and the same id replayed again skips a.
                TestPostgres.journalRowCount(StepRef(wf, "a")) shouldBe 1
                j.lookup(StepRef(wf, "a")).shouldBeInstanceOf<StepOutcome.Completed>()
                TestPostgres.findWorkflow(wf).shouldNotBeNull().status shouldBe StepStatus.RUNNING.name
                Suspendo.workflow(wf, j, block = abBody(counts))
                counts.a.get() shouldBe 1 // exactly once across all three invocations
                counts.b.get() shouldBe 2
            }
        }
    }

    /** A pooled journal wired the way a host app wires it in production. */
    private fun journal(): PostgresJournal =
        PostgresJournal(TestPostgres.dataSource, WorkerId("runstart-140-${UUID.randomUUID()}"), leaseDuration = 30.seconds)

    /**
     * Run 1 under [wf]: step a completes, step b fails (single attempt, so the
     * invocation rethrows the original error) and the host finalizes the
     * header FAILED — ordinary replay failures never reach the header
     * ([PostgresJournal.markWorkflowFailed] is the explicit terminal lever).
     */
    // LongParameterList: (journal, wf, counts) is one seeding unit — splitting
    // it would scatter the scenario's state machine across test bodies.
    @Suppress("LongParameterList")
    private suspend fun firstRunCompletesAFailsB(
        journal: PostgresJournal,
        wf: WorkflowId,
        counts: InvocationCounts,
    ) {
        shouldThrow<IllegalStateException> {
            Suspendo.workflow(wf, journal) {
                step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
                step("b") { counts.b.incrementAndGet(); error("boom") }
            }
        }
        journal.markWorkflowFailed(wf)
    }

    /** The deterministic A→B body every replay after run 1 executes (same step sequence — the D2 replay contract). */
    private fun abBody(counts: InvocationCounts): suspend WorkflowContext.() -> String? = {
        step("a") { counts.a.incrementAndGet(); """{"a":1}""" }
        step("b") { counts.b.incrementAndGet(); """{"b":2}""" }
    }

    /** Per-body invocation counters — the double-execution observables of this spec. */
    private class InvocationCounts {
        val a = AtomicInteger(0)
        val b = AtomicInteger(0)
    }
}

/**
 * The reproduction seam (#140): parks the replayed invocation exactly between
 * its journal reads and its first journal write — a pure coroutine handshake,
 * no sleep and no timing race. The first [markRunning] signals [parked] (the
 * caller may now run the prune) and then suspends on [release] BEFORE
 * delegating, so the parked replay holds no locks and no transaction.
 */
private class ParkedAtFirstWrite(
    private val delegate: PostgresJournal,
    private val parked: CompletableDeferred<Unit>,
    private val release: CompletableDeferred<Unit>,
) : Journal by delegate {

    private var parkedYet = false

    override suspend fun markRunning(ref: StepRef) {
        if (!parkedYet) {
            parkedYet = true
            parked.complete(Unit)
            release.await()
        }
        delegate.markRunning(ref)
    }
}

/**
 * The safe-side seam: signals [firstWriteCommitted] only AFTER the replay's
 * first write has committed — the ordering in which the prune must lose.
 */
private class SignalAfterFirstWrite(
    private val delegate: PostgresJournal,
    private val firstWriteCommitted: CompletableDeferred<Unit>,
) : Journal by delegate {

    private var signaled = false

    override suspend fun markRunning(ref: StepRef) {
        delegate.markRunning(ref)
        if (!signaled) {
            signaled = true
            firstWriteCommitted.complete(Unit)
        }
    }
}
