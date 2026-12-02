package dev.suspendo.sqlite

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractSideEffectJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope

/**
 * The shared side-effect journal contract ([AbstractSideEffectJournalContract], D12/D13)
 * against in-memory SQLite, plus SQLite-specific assertions: verbatim TEXT payload storage,
 * cross-connection `BEGIN IMMEDIATE` `recordIntent` race atomicity, and corrupt-status guard.
 */
class SqliteJournalSideEffectContractSpec : AbstractSideEffectJournalContract({ SqliteJournal("jdbc:sqlite::memory:") }) {
    init {
        test("SideEffectRow rejects an unknown status loudly") {
            val corrupt = SideEffectRow("wf-1", "charge", "key-1", "BOGUS", null, null)
            shouldThrow<IllegalStateException> { corrupt.toRecord() }
        }

        test("side-effect payload formatting is preserved verbatim as TEXT without JSON normalization") {
            SqliteJournal("jdbc:sqlite::memory:").use { journal ->
                val ref = StepRef(WorkflowId("se-sqlite-verbatim"), "charge")
                val unnormalized = """{"currency":"EUR",  "amount":42}"""
                journal.recordIntent(ref, "key-verbatim")
                journal.completeSideEffect(ref, unnormalized)
                journal.lookupSideEffect(ref)?.payload shouldBe unnormalized
            }
        }

        test("concurrent recordIntent across two SQLite connections lets exactly one create and pins the winner's key") {
            val dir = TestSqlite.newDirectory("side-effect-race")
            val url = TestSqlite.fileUrl(dir)
            SqliteJournal(url).use { firstJournal ->
                SqliteJournal(url).use { secondJournal ->
                    val ref = StepRef(WorkflowId("se-sqlite-race"), "charge")
                    val gate = CompletableDeferred<Unit>()
                    val results = coroutineScope {
                        val first = async { gate.await(); firstJournal.recordIntent(ref, "key-a") }
                        val second = async { gate.await(); secondJournal.recordIntent(ref, "key-b") }
                        gate.complete(Unit)
                        awaitAll(first, second)
                    }

                    results.count { it.created } shouldBe 1
                    results.count { !it.created } shouldBe 1
                    val winnerKey = results.single { it.created }.record.idempotencyKey
                    results.map { it.record.idempotencyKey }.toSet() shouldBe setOf(winnerKey)
                }
            }
        }
    }
}
