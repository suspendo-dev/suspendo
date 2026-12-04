package dev.suspendo.sqlite

import dev.suspendo.core.SendUpdateResult
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.WorkflowId
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.test.VirtualClock
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant

/**
 * Verifies the in-place upgrade that adds the update reply/expiry columns to pre-V7
 * SQLite signal tables (D19, issue #112): a 0.4-shaped `suspendo_signal_waits` (no
 * `reply_payload` / `replied_at`) and `suspendo_signals` (no `expires_at`) are ALTERed
 * on open, with every existing row carried over, after which the update operations work.
 */
class SqliteUpdateRepliesMigrationSpec : FunSpec({

    test("pre-V7 signal tables are upgraded in place and support the update operations") {
        val dbFile = Files.createTempFile("suspendo-legacy-updates", ".db").toFile()
        dbFile.deleteOnExit()
        val jdbcUrl = "jdbc:sqlite:${dbFile.absolutePath}"

        // provision the pre-0.5 shape: signal and wait tables without the D19 columns
        DriverManager.getConnection(jdbcUrl).use { connection ->
            connection.createStatement().use { statement ->
                statement.execute(
                    """
                    CREATE TABLE suspendo_signals (
                        signal_id        INTEGER PRIMARY KEY AUTOINCREMENT,
                        workflow_id      TEXT    NOT NULL,
                        signal_name      TEXT    NOT NULL,
                        idempotency_key  TEXT    NULL,
                        payload          TEXT    NULL,
                        status           TEXT    NOT NULL CHECK (status IN ('PENDING', 'CONSUMED')),
                        received_at      INTEGER NOT NULL,
                        consumed_at      INTEGER NULL,
                        consumed_by_wait TEXT    NULL
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    """
                    CREATE TABLE suspendo_signal_waits (
                        workflow_id      TEXT    NOT NULL,
                        wait_name        TEXT    NOT NULL,
                        signal_name      TEXT    NOT NULL,
                        deadline         INTEGER NULL,
                        status           TEXT    NOT NULL CHECK (status IN ('WAITING', 'RESOLVED', 'TIMED_OUT')),
                        resolved_payload TEXT    NULL,
                        PRIMARY KEY (workflow_id, wait_name)
                    )
                    """.trimIndent(),
                )
                statement.execute(
                    "INSERT INTO suspendo_signals " +
                        "(workflow_id, signal_name, idempotency_key, payload, status, received_at) " +
                        "VALUES ('upd-legacy', 'payment', NULL, '\"carried\"', 'PENDING', 1000)",
                )
            }
        }

        val clock = VirtualClock(Instant.ofEpochMilli(10_000))
        val journal = SqliteJournal(jdbcUrl, clock = clock)

        // the carried-over row survives the rebuild and is consumable at its wait
        val wf = WorkflowId("upd-legacy")
        val ref = SignalWaitRef(wf, "payment")
        val resolved = journal.resolveOrRegisterWait(ref, "payment", deadline = null, now = clock.now())
        resolved.status shouldBe SignalWaitStatus.RESOLVED
        resolved.resolvedPayload shouldBe "\"carried\""

        // the update operations work on the upgraded tables
        val sent = journal.sendUpdate(wf, "manager-approval", "\"ok\"")
            .shouldBeInstanceOf<SendUpdateResult.Accepted>()
        val approvalWait = SignalWaitRef(wf, "manager-approval")
        journal.resolveOrRegisterWait(approvalWait, "manager-approval", deadline = null, now = clock.now())
            .status shouldBe SignalWaitStatus.RESOLVED
        journal.recordUpdateReply(wf, "manager-approval", "\"noted\"")
        val reply = journal.lookupUpdateReply(sent.updateId).shouldBeInstanceOf<UpdateReplyLookup.Replied>().record
        reply.replyPayload shouldBe "\"noted\""
        reply.repliedAt.shouldNotBeNull()
        journal.listSignals(wf, "payment").single().status shouldBe SignalStatus.CONSUMED
        journal.close()
    }
})
