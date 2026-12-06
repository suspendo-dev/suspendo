package dev.suspendo.postgres

import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.UUID

/**
 * Concurrency contract of the transactional completion (issue #5 acceptance
 * criteria; Testcontainers; requires a Docker daemon — see the module README).
 *
 * Workers are parked on a gate so every completion is truly in flight at the
 * same moment, then released simultaneously: the unique index on
 * (workflow_id, step_name) plus the ON CONFLICT guard must let exactly one
 * worker record its result, with that same result visible to all of them —
 * for an unjournaled step, a RUNNING step, and a FAILED step (failed is not
 * terminal, but only one re-attempt's completion may land).
 */
class PostgresJournalConcurrencySpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        test("racing completions of an unjournaled step: exactly one wins, identical result visible to all") {
            val ref = StepRef(WorkflowId("wf-race-" + UUID.randomUUID()), "charge")
            val payloads = (1..WORKERS).map { """{"worker": "$it"}""" }

            val outcomes = raceComplete(journal, ref, payloads)

            TestPostgres.journalRowCount(ref) shouldBe 1
            val winner = checkNotNull((journal.lookup(ref) as? StepOutcome.Completed)?.payload) {
                "the step must be completed after the race"
            }
            payloads.contains(winner) shouldBe true
            outcomes.forEach { observed ->
                observed shouldBe StepOutcome.Completed(winner)
            }
        }

        test("racing completions of a RUNNING step: the row is completed exactly once") {
            val ref = StepRef(WorkflowId("wf-race-" + UUID.randomUUID()), "charge")
            journal.markRunning(ref)
            val payloads = (1..WORKERS).map { """{"worker": "$it"}""" }

            val outcomes = raceComplete(journal, ref, payloads)

            TestPostgres.journalRowCount(ref) shouldBe 1
            val winner = checkNotNull((journal.lookup(ref) as? StepOutcome.Completed)?.payload) {
                "the step must be completed after the race"
            }
            payloads.contains(winner) shouldBe true
            outcomes.forEach { observed ->
                observed shouldBe StepOutcome.Completed(winner)
            }
        }

        test("racing completions of a FAILED step: the re-attempt supersedes it exactly once") {
            val ref = StepRef(WorkflowId("wf-race-" + UUID.randomUUID()), "charge")
            journal.fail(ref, StepOutcome.Failed("gateway down", retryable = false))
            val payloads = (1..WORKERS).map { """{"worker": "$it"}""" }

            val outcomes = raceComplete(journal, ref, payloads)

            TestPostgres.journalRowCount(ref) shouldBe 1
            val winner = checkNotNull((journal.lookup(ref) as? StepOutcome.Completed)?.payload) {
                "the step must be completed after the race"
            }
            payloads.contains(winner) shouldBe true
            outcomes.forEach { observed ->
                observed shouldBe StepOutcome.Completed(winner)
            }
        }
    }
})

/**
 * Workers parked on a gate, released together, returning what each observed.
 *
 * The race dispatcher is injected (issue #215) with a multithreaded default:
 * the 8-way completion race must stay a real race — on a single-thread
 * dispatcher the workers would serialize and the spec would verify nothing.
 */
@Suppress("LongParameterList") // the injected dispatcher (issue #215) makes four
private suspend fun raceComplete(
    journal: Journal,
    ref: StepRef,
    payloads: List<String>,
    io: CoroutineDispatcher = Dispatchers.IO,
): List<StepOutcome?> = coroutineScope {
    val gate = CompletableDeferred<Unit>()
    val ready = List(payloads.size) { CompletableDeferred<Unit>() }
    val workers = payloads.mapIndexed { index, payload ->
        async(io, start = CoroutineStart.LAZY) {
            ready[index].complete(Unit)
            gate.await()
            journal.complete(ref, StepOutcome.Completed(payload))
            journal.lookup(ref)
        }
    }
    workers.forEach { it.start() }
    ready.forEach { it.await() }
    gate.complete(Unit)
    workers.map { it.await() }
}

private const val WORKERS = 8
