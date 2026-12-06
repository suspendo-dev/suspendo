package dev.suspendo.postgres

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.SendSignalResult
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * The payload-column storage contract against a real Postgres (Testcontainers;
 * requires a Docker daemon — see the module README): every user-payload column
 * round-trips any `String?` (D13 amendment, issue #191). A payload Postgres
 * accepts as `jsonb` stays stored unwrapped (asserted with raw SQL); anything
 * Postgres rejects is stored as the raw-payload wrapper in every column —
 * signals, events, queue items, side effects — and every lookup, list, and
 * poll answers the exact string that was written. The wait claim's copy binds
 * the signal's stored text column-to-column, so `resolved_payload` holds the
 * wrapper too while the record returned to the caller carries the original.
 */
class PostgresPayloadColumnsSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)

        fun newWorkflow(tag: String): WorkflowId = WorkflowId("cols-$tag-${UUID.randomUUID()}")

        /** The raw stored [column] text of the one [table] row keyed by [keyColumn] under [workflowId]. */
        // LongParameterList: the raw probe names the table, column, key column, key value, and workflow.
        @Suppress("LongParameterList")
        fun storedPayload(table: String, column: String, keyColumn: String, keyValue: String, workflowId: WorkflowId): String? =
            TestPostgres.withConnection { connection ->
                connection.prepareStatement(
                    "SELECT $column FROM $table WHERE workflow_id = ? AND $keyColumn = ?",
                ).use { statement ->
                    statement.setString(1, workflowId.value)
                    statement.setString(2, keyValue)
                    statement.executeQuery().use { rows ->
                        check(rows.next()) { "no $table row for ($workflowId, $keyColumn=$keyValue)" }
                        rows.getString(column)
                    }
                }
            }

        /** The raw stored payload of the one row in the queue-items table. */
        fun storedQueuePayload(queueName: String): String? = TestPostgres.withConnection { connection ->
            connection.prepareStatement(
                "SELECT payload FROM $QUEUE_ITEMS_TABLE_NAME WHERE queue_name = ?",
            ).use { statement ->
                statement.setString(1, queueName)
                statement.executeQuery().use { rows ->
                    check(rows.next()) { "no queue item for $queueName" }
                    rows.getString("payload")
                }
            }
        }

        test("a plain-text signal is stored as the wrapper; every lookup returns the original") {
            val wf = newWorkflow("plain")
            val ref = SignalWaitRef(wf, "approval")

            journal.sendSignal(wf, "approval", PLAIN_PAYLOAD).shouldBeInstanceOf<SendSignalResult.Accepted>()
            // jsonb normalizes the wrapper document (a space after the member colon), so the
            // storage assertions pin the wrapper key plus the lossless unwrap, not byte shape
            val stored = storedPayload(SIGNALS_TABLE_NAME, "payload", "signal_name", "approval", wf).shouldNotBeNull()
            (stored.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe true
            unwrapRawPayload(stored) shouldBe PLAIN_PAYLOAD

            journal.listSignals(wf, "approval").single().payload shouldBe PLAIN_PAYLOAD

            val resolved = journal.resolveOrRegisterWait(ref, "approval", deadline = null, now = Instant.EPOCH)
            resolved.status shouldBe SignalWaitStatus.RESOLVED
            resolved.resolvedPayload shouldBe PLAIN_PAYLOAD
            // the claim copies the stored text column-to-column — the wrapper, not the original
            val storedResolved = storedPayload(SIGNAL_WAITS_TABLE_NAME, "resolved_payload", "wait_name", "approval", wf)
                .shouldNotBeNull()
            (storedResolved.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe true
            unwrapRawPayload(storedResolved) shouldBe PLAIN_PAYLOAD
            journal.lookupSignalWait(ref).shouldNotBeNull().resolvedPayload shouldBe PLAIN_PAYLOAD
        }

        test("a JSON signal is stored unwrapped — the column holds the JSON text, not the wrapper") {
            val wf = newWorkflow("json")
            journal.sendSignal(wf, "approval", JSON_PAYLOAD)
            storedPayload(SIGNALS_TABLE_NAME, "payload", "signal_name", "approval", wf) shouldBe JSON_PAYLOAD
            journal.listSignals(wf, "approval").single().payload shouldBe JSON_PAYLOAD
        }

        test("a plain-text event is stored as the wrapper; every poll returns the original") {
            val wf = newWorkflow("plain")
            journal.publishEventRecord(wf, "progress", PLAIN_PAYLOAD)
            val stored = storedPayload(WORKFLOW_EVENTS_TABLE_NAME, "payload", "event_name", "progress", wf)
                .shouldNotBeNull()
            (stored.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe true
            unwrapRawPayload(stored) shouldBe PLAIN_PAYLOAD
            journal.pollLatestEvent(wf, "progress").shouldNotBeNull().payload shouldBe PLAIN_PAYLOAD
        }

        test("a JSON event is stored unwrapped and polls back the JSON text") {
            val wf = newWorkflow("json")
            journal.publishEventRecord(wf, "progress", JSON_PAYLOAD)
            storedPayload(WORKFLOW_EVENTS_TABLE_NAME, "payload", "event_name", "progress", wf) shouldBe JSON_PAYLOAD
            journal.pollLatestEvent(wf, "progress").shouldNotBeNull().payload shouldBe JSON_PAYLOAD
        }

        test("a plain-text queue item is stored as the wrapper; every claim and read returns the original") {
            val q = "cols-plain-${UUID.randomUUID()}"
            val accepted = journal.enqueue(q, PLAIN_PAYLOAD).shouldBeInstanceOf<EnqueueResult.Accepted>()
            val stored = storedQueuePayload(q).shouldNotBeNull()
            (stored.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe true
            unwrapRawPayload(stored) shouldBe PLAIN_PAYLOAD

            val claimed = journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                .shouldNotBeNull()
            claimed.payload shouldBe PLAIN_PAYLOAD
            journal.getQueueItem(accepted.itemId).shouldNotBeNull().payload shouldBe PLAIN_PAYLOAD
            journal.listQueueItems(q).single().payload shouldBe PLAIN_PAYLOAD
        }

        test("a JSON queue item is stored unwrapped and claims back the JSON text") {
            val q = "cols-json-${UUID.randomUUID()}"
            journal.enqueue(q, JSON_PAYLOAD).shouldBeInstanceOf<EnqueueResult.Accepted>()
            storedQueuePayload(q) shouldBe JSON_PAYLOAD
            journal.claimNextItem(q, maxConcurrency = 1, workerId = "w1", leaseDuration = Duration.ofSeconds(30))
                .shouldNotBeNull().payload shouldBe JSON_PAYLOAD
        }

        test("a plain-text side-effect payload is stored as the wrapper; the lookup returns the original") {
            val ref = StepRef(newWorkflow("plain"), "charge")
            journal.recordIntent(ref, "key-plain")
            journal.completeSideEffect(ref, PLAIN_PAYLOAD)
            val stored = storedPayload(SIDE_EFFECT_TABLE_NAME, "payload", "step_name", "charge", ref.workflowId)
                .shouldNotBeNull()
            (stored.contains(RAW_PAYLOAD_WRAPPER_KEY)) shouldBe true
            unwrapRawPayload(stored) shouldBe PLAIN_PAYLOAD
            journal.lookupSideEffect(ref).shouldNotBeNull().payload shouldBe PLAIN_PAYLOAD
        }

        test("a JSON side-effect payload is stored unwrapped and looks up as the JSON text") {
            val ref = StepRef(newWorkflow("json"), "charge")
            journal.recordIntent(ref, "key-json")
            journal.completeSideEffect(ref, JSON_PAYLOAD)
            storedPayload(SIDE_EFFECT_TABLE_NAME, "payload", "step_name", "charge", ref.workflowId) shouldBe JSON_PAYLOAD
            journal.lookupSideEffect(ref).shouldNotBeNull().payload shouldBe JSON_PAYLOAD
        }
    }
})

private const val PLAIN_PAYLOAD = "sent"
private const val JSON_PAYLOAD = """{"amount": 42}"""
