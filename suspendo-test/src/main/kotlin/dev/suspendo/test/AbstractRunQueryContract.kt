package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.PayloadDecodeException
import dev.suspendo.core.RunQuery
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.Suspendo
import dev.suspendo.core.SignalJournal
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.StepStatus
import dev.suspendo.core.StepStatusCounts
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import kotlinx.serialization.serializer
import java.time.Instant

/** A schema hash recorded directly, so the snapshot's hash column is deterministic. */
private const val SCHEMA_HASH: String = "hash-1"

/**
 * The canonical contract for the optional read-only [RunQuery] capability
 * (design notes, D24; issue #277): every journal that opts in must satisfy
 * these cases, so the per-run snapshot an HTTP handler or dashboard renders
 * stays pinned across implementations instead of drifting per backend.
 *
 * Every case reads through the public entry points — [Suspendo.queryRun] and
 * [Suspendo.readStepResult] — because those are the calls adopters make.
 * Like [AbstractRunListingContract], every case asks the factory for a
 * **fresh** journal; a backend whose storage is shared across instances
 * (Postgres) resets it inside the factory, and the factory returns `null`
 * when the backend is unavailable (no Docker daemon) — no cases registered.
 *
 * Subclasses supply [markTerminal] (the backend's engine-verdict lever) and
 * [hasDurableStepRows] — whether step rows carry durable state (RUNNING rows
 * and timestamps): the SQL backends do, the in-memory journal records
 * outcomes only (RUNNING is lease state, D5), so a mid-flight step appears
 * only on the former and [RunStepRow.updatedAt] is answered only by it.
 */
public abstract class AbstractRunQueryContract<T>(
    newJournal: () -> T?,
    private val markTerminal: suspend (T, WorkflowId) -> Unit,
    private val hasDurableStepRows: Boolean = false,
) : FunSpec({

    fun freshJournal(): T = requireNotNull(newJournal())

    if (newJournal() != null) {
        test("an unknown id queries null — never started means no header and no child rows") {
            Suspendo.queryRun(freshJournal(), WorkflowId("run-query-never-started")).shouldBeNull()
        }

        test("a mid-flight run snapshots its header, steps, pending timer, and open wait") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-midflight")
            // Fixed, second-aligned instants: exact round-trips on every backend clock, and the
            // open wait's deadline is far enough ahead that no backend times it out mid-case.
            val dueAt = Instant.EPOCH
            val deadline = Instant.parse("2100-01-01T00:00:00Z")
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("""{"amount":42}""", SCHEMA_HASH))
            journal.markRunning(StepRef(wf, "notify"))
            journal.scheduleTimer(TimerRecord(TimerRef(wf, "remind"), dueAt, TimerStatus.SCHEDULED))
            val spent = TimerRecord(TimerRef(wf, "spent"), Instant.EPOCH, TimerStatus.SCHEDULED)
            journal.scheduleTimer(spent)
            journal.markTimerFired(spent.ref)
            val approval = SignalWaitRef(wf, "approval")
            journal.resolveOrRegisterWait(approval, "approve", deadline, Instant.EPOCH)
            journal.resolveOrRegisterWait(SignalWaitRef(wf, "skip"), "skip", Instant.EPOCH, Instant.EPOCH)

            val snapshot = Suspendo.queryRun(journal, wf).shouldNotBeNull()
            val charge = snapshot.steps.first { it.name == "charge" }
            val header = snapshot.header.shouldNotBeNull()

            snapshot.workflowId shouldBe wf
            header.status shouldBe StepStatus.RUNNING
            header.fence shouldBe 0L
            snapshot.steps.map { it.name } shouldBe
                if (hasDurableStepRows) listOf("charge", "notify") else listOf("charge")
            // RunStepRow carries no payload member: the snapshot cannot leak step results —
            // the typed read (below) is the only payload door. Equality pins every listed field.
            charge shouldBe RunStepRow(
                name = "charge",
                status = StepStatus.COMPLETED,
                attempt = 1,
                retryable = null,
                errorMessage = null,
                schemaHash = SCHEMA_HASH,
                updatedAt = charge.updatedAt,
            )
            if (hasDurableStepRows) charge.updatedAt.shouldNotBeNull() else charge.updatedAt.shouldBeNull()
            snapshot.pendingTimers shouldBe listOf(TimerRecord(TimerRef(wf, "remind"), dueAt, TimerStatus.SCHEDULED))
            snapshot.openWaits shouldBe listOf(
                SignalWaitRecord(approval, "approve", deadline, SignalWaitStatus.WAITING),
            )
        }

        test("a terminal run snapshots its verdict with the recorded rows still listed") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-terminal")
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("42"))
            markTerminal(journal, wf)

            val snapshot = Suspendo.queryRun(journal, wf).shouldNotBeNull()

            snapshot.header.shouldNotBeNull().status shouldBe StepStatus.COMPLETED
            snapshot.steps.map { it.name } shouldBe listOf("charge")
            snapshot.pendingTimers shouldBe emptyList()
            snapshot.openWaits shouldBe emptyList()
        }

        test("a headerless run with step rows answers a headerless snapshot, not null") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-headerless")
            journal.complete(StepRef(wf, "legacy"), StepOutcome.Completed(null))

            val snapshot = Suspendo.queryRun(journal, wf).shouldNotBeNull()

            snapshot.header.shouldBeNull()
            snapshot.steps.map { it.name } shouldBe listOf("legacy")
        }

        test("readStepResult round-trips a completed payload, reified and explicit serializer") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-read")
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("42"))

            Suspendo.readStepResult<Int>(journal, wf, "charge") shouldBe 42
            Suspendo.readStepResult(journal, wf, "charge", serializer<Int>()) shouldBe 42
        }

        test("a null payload decodes only into a nullable type (D23)") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-null-payload")
            journal.complete(StepRef(wf, "bare"), StepOutcome.Completed(null))

            Suspendo.readStepResult<Int?>(journal, wf, "bare") shouldBe null
            shouldThrow<PayloadDecodeException> { Suspendo.readStepResult<Int>(journal, wf, "bare") }
        }

        test("payload drift surfaces as PayloadDecodeException") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-drift")
            journal.complete(StepRef(wf, "drift"), StepOutcome.Completed("""{"unexpected":true}"""))

            shouldThrow<PayloadDecodeException> { Suspendo.readStepResult<Int>(journal, wf, "drift") }
        }

        test("a step that has not completed reads null — RUNNING, FAILED, or absent") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-uncompleted")
            journal.markRunning(StepRef(wf, "inflight"))
            journal.fail(StepRef(wf, "boom"), StepOutcome.Failed("smtp down", retryable = true))

            Suspendo.readStepResult<Int>(journal, wf, "inflight").shouldBeNull()
            Suspendo.readStepResult<Int>(journal, wf, "boom").shouldBeNull()
            Suspendo.readStepResult<Int>(journal, wf, "never").shouldBeNull()
        }

        test("a query never writes: row counts and the header fence are unchanged across queries") {
            val journal = freshJournal()
            val wf = WorkflowId("run-query-readonly")
            journal.complete(StepRef(wf, "charge"), StepOutcome.Completed("42"))
            val first = Suspendo.queryRun(journal, wf).shouldNotBeNull()
            // A real write on another run between the reads: any header touch by queryRun
            // would move this run's fence/rows — they must come back identical.
            journal.markRunning(StepRef(WorkflowId("run-query-readonly-other"), "x"))
            val counts = journal.statusCounts()

            val second = Suspendo.queryRun(journal, wf).shouldNotBeNull()

            second.header shouldBe first.header
            second.steps shouldBe first.steps
            second.pendingTimers shouldBe first.pendingTimers
            second.openWaits shouldBe first.openWaits
            journal.statusCounts() shouldBe counts
        }
    }
}) where T : Journal, T : RunQuery, T : StepStatusCounts, T : SignalJournal
