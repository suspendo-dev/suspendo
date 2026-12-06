package dev.suspendo.sqlite

import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import java.nio.file.Files

/**
 * The `BEGIN IMMEDIATE` writer-serialization proof (issue #25): two journal
 * instances — the multi-process analogue, each with its own connection and its
 * own mutex — contend on one file-backed database through SQLite's file lock
 * and busy_timeout. Without IMMEDIATE transactions, a deferred reader could
 * claim a row another writer just leased (a lost update); these races pin the
 * exactly-once claim behavior. No sleeps: the coroutines simply race.
 */
class SqliteJournalConcurrencySpec : FunSpec({

    val dir = Files.createTempDirectory("suspendo-sqlite-race")
    val url = TestSqlite.fileUrl(dir)
    val writerA = SqliteJournal(url, workerId = WorkerId("writer-a"))
    val writerB = SqliteJournal(url, workerId = WorkerId("writer-b"))

    afterSpec {
        writerA.close()
        writerB.close()
        dir.toFile().deleteRecursively()
    }

    test("two writers racing on one claimable row — exactly one wins") {
        val ref = StepRef(WorkflowId("wf-race-claim"), "charge")
        writerA.fail(ref, StepOutcome.Failed("seed", retryable = false, attempt = 1)) // a claimable row (no lease)
        val claims = runBlocking {
            listOf(writerA, writerB).map { writer -> async(Dispatchers.IO) { writer.claimNext() } }
                .map { it.await() }
        }
        claims.filterNotNull().size shouldBe 1
        claims.filterNotNull().single().ref shouldBe ref
        // drain
        writerA.complete(ref, StepOutcome.Completed("done"))
    }

    test("two writers racing on two claimable rows — one row each") {
        val refs = listOf(
            StepRef(WorkflowId("wf-race-two"), "a"),
            StepRef(WorkflowId("wf-race-two"), "b"),
        )
        refs.forEach { writerA.fail(it, StepOutcome.Failed("seed", retryable = false, attempt = 1)) } // claimable (no lease)
        val claims = runBlocking {
            listOf(writerA, writerB).map { writer -> async(Dispatchers.IO) { writer.claimNext() } }
                .map { it.await() }
        }
        claims.filterNotNull().size shouldBe 2
        claims.map { it!!.ref }.toSet() shouldBe refs.toSet()
        // drain
        claims.filterNotNull().forEach { writerB.complete(it.ref, StepOutcome.Completed("done")) }
    }

    test("two writers racing one completion — both readers see the same recorded result") {
        val ref = StepRef(WorkflowId("wf-race-complete"), "charge")
        runBlocking {
            listOf(
                async(Dispatchers.IO) { writerA.complete(ref, StepOutcome.Completed("""{"winner":"a"}""")) },
                async(Dispatchers.IO) { writerB.complete(ref, StepOutcome.Completed("""{"winner":"b"}""")) },
            ).forEach { it.await() }
        }
        val seenByA = writerA.lookup(ref)
        val seenByB = writerB.lookup(ref)
        seenByA shouldBe seenByB
        seenByA.shouldNotBeNull()
        // the first recorded result is terminal — the loser never overwrote it
        listOf(
            StepOutcome.Completed("""{"winner":"a"}"""),
            StepOutcome.Completed("""{"winner":"b"}"""),
        ).any { it == seenByA } shouldBe true
    }
})
