package dev.suspendo.sqlite

import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractSignalJournalContract
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.Instant

/**
 * Shared [AbstractSignalJournalContract] (D13/D17) against SQLite, plus SQLite-specific
 * assertions: verbatim TEXT payload storage, cross-connection `BEGIN IMMEDIATE`
 * deduplication and consumption race atomicity, and corrupt-status guards.
 */
class SqliteJournalSignalContractSpec : AbstractSignalJournalContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:") },
    markTerminal = { journal, workflowId, completed ->
        val sqlite = journal as SqliteJournal
        if (completed) sqlite.markWorkflowCompleted(workflowId) else sqlite.markWorkflowFailed(workflowId)
    },
) {
    init {
        test("SignalRowCodec rejects unknown signal and wait statuses loudly") {
            shouldThrow<IllegalStateException> { SignalRowCodec.parseSignalStatus("BOGUS") }
            shouldThrow<IllegalStateException> { SignalRowCodec.parseWaitStatus("BOGUS") }
        }

        test("signal payload formatting is preserved verbatim as TEXT without JSON normalization") {
            SqliteJournal("jdbc:sqlite::memory:").use { journal ->
                val wf = WorkflowId("sig-sqlite-verbatim")
                val ref = SignalWaitRef(wf, "approval")
                val unnormalized = """{"reviewer":"alice",  "approved":true}"""

                journal.sendSignal(wf, "approval", unnormalized).shouldBeInstanceOf<SendSignalResult.Accepted>()
                val resolved = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = Instant.EPOCH)
                resolved.status shouldBe SignalWaitStatus.RESOLVED
                resolved.resolvedPayload shouldBe unnormalized
            }
        }

        test("concurrent sendSignal with the same idempotencyKey across two SQLite connections accepts once") {
            val dir = TestSqlite.newDirectory("signal-dedup-race")
            val url = TestSqlite.fileUrl(dir)
            SqliteJournal(url).use { firstJournal ->
                SqliteJournal(url).use { secondJournal ->
                    val wf = WorkflowId("sig-sqlite-race")
                    val gate = CompletableDeferred<Unit>()
                    val results = coroutineScope {
                        val first = async { gate.await(); firstJournal.sendSignal(wf, "evt", """{"n":1}""", "k-1") }
                        val second = async { gate.await(); secondJournal.sendSignal(wf, "evt", """{"n":1}""", "k-1") }
                        gate.complete(Unit)
                        awaitAll(first, second)
                    }

                    results.count { it is SendSignalResult.Accepted } shouldBe 1
                    results.count { it is SendSignalResult.Duplicate } shouldBe 1
                    firstJournal.listSignals(wf, "evt").size shouldBe 1
                }
            }
        }
    }
}
