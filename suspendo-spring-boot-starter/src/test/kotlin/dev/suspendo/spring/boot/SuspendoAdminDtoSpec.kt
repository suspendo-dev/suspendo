package dev.suspendo.spring.boot

import dev.suspendo.core.PruneResult
import dev.suspendo.core.QueueItemId
import dev.suspendo.core.QueueItemRecord
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.RunSnapshot
import dev.suspendo.core.RunSnapshotHeader
import dev.suspendo.core.RunStepRow
import dev.suspendo.core.RunSummary
import dev.suspendo.core.SignalWaitRecord
import dev.suspendo.core.SignalWaitRef
import dev.suspendo.core.SignalWaitStatus
import dev.suspendo.core.StepStatus
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.time.Instant

/**
 * The admin endpoints' wire mappings ([SuspendoAdminDto]) pinned field by
 * field (issue #293): the workflow id flattens to its string value, enums
 * render as their names, instants render as ISO-8601 strings, and
 * backend-optional fields render absent as `null` — never empty strings.
 */
class SuspendoAdminDtoSpec : FunSpec({

    test("RunSummary flattens to the Ktor wire shape — counts by name, lease pair, ISO instant") {
        val dto = RunSummary(
            workflowId = WorkflowId("wf-1"),
            statusCounts = mapOf(StepStatus.RUNNING to 1, StepStatus.FAILED to 2),
            lastActivityAt = Instant.parse("2026-12-20T10:15:30Z"),
            leasedBy = "worker-7",
            leaseUntil = Instant.parse("2026-12-20T10:45:30Z"),
        ).toDto()
        dto.workflowId shouldBe "wf-1"
        dto.statusCounts shouldBe mapOf("RUNNING" to 1, "FAILED" to 2)
        dto.lastActivityAt shouldBe "2026-12-20T10:15:30Z"
        dto.leasedBy shouldBe "worker-7"
        dto.leaseUntil shouldBe "2026-12-20T10:45:30Z"
    }

    test("RunSummary's backend-absent fields render null, not empty strings") {
        val dto = RunSummary(WorkflowId("wf-2"), emptyMap(), null, null, null).toDto()
        dto.statusCounts shouldBe emptyMap()
        dto.lastActivityAt shouldBe null
        dto.leasedBy shouldBe null
        dto.leaseUntil shouldBe null
    }

    test("RunSnapshot flattens whole: header, steps, timers, waits") {
        val snapshot = RunSnapshot(
            workflowId = WorkflowId("wf-1"),
            header = RunSnapshotHeader(StepStatus.RUNNING, Instant.parse("2026-12-20T10:00:00Z"), fence = 7L),
            steps = listOf(
                RunStepRow(
                    name = "charge",
                    status = StepStatus.FAILED,
                    attempt = 3,
                    retryable = true,
                    errorMessage = "smtp down",
                    schemaHash = "sha-1",
                    updatedAt = Instant.parse("2026-12-20T10:01:00Z"),
                ),
            ),
            pendingTimers = listOf(
                TimerRecord(
                    TimerRef(WorkflowId("wf-1"), "remind"),
                    Instant.parse("2026-12-20T11:00:00Z"),
                    TimerStatus.SCHEDULED,
                ),
            ),
            openWaits = listOf(
                SignalWaitRecord(
                    SignalWaitRef(WorkflowId("wf-1"), "approval"),
                    "approve",
                    Instant.parse("2026-12-20T12:00:00Z"),
                    SignalWaitStatus.WAITING,
                ),
            ),
        ).toDto()
        snapshot.workflowId shouldBe "wf-1"
        snapshot.header?.status shouldBe "RUNNING"
        snapshot.header?.updatedAt shouldBe "2026-12-20T10:00:00Z"
        snapshot.header?.fence shouldBe 7L
        snapshot.steps[0].name shouldBe "charge"
        snapshot.steps[0].status shouldBe "FAILED"
        snapshot.steps[0].attempt shouldBe 3
        snapshot.steps[0].retryable shouldBe true
        snapshot.steps[0].errorMessage shouldBe "smtp down"
        snapshot.steps[0].schemaHash shouldBe "sha-1"
        snapshot.steps[0].updatedAt shouldBe "2026-12-20T10:01:00Z"
        snapshot.pendingTimers[0].name shouldBe "remind"
        snapshot.pendingTimers[0].dueAt shouldBe "2026-12-20T11:00:00Z"
        snapshot.openWaits[0].name shouldBe "approval"
        snapshot.openWaits[0].signalName shouldBe "approve"
        snapshot.openWaits[0].deadline shouldBe "2026-12-20T12:00:00Z"
    }

    test("a headerless snapshot and absent step detail render nulls") {
        val snapshot = RunSnapshot(
            workflowId = WorkflowId("wf-legacy"),
            header = null,
            steps = listOf(
                RunStepRow(
                    "audit",
                    StepStatus.COMPLETED,
                    attempt = 1,
                    retryable = null,
                    errorMessage = null,
                    schemaHash = null,
                    updatedAt = null,
                ),
                RunStepRow(
                    "notify",
                    StepStatus.FAILED,
                    attempt = 2,
                    retryable = false,
                    errorMessage = "wall timeout",
                    schemaHash = null,
                    updatedAt = null,
                ),
            ),
            pendingTimers = emptyList(),
            openWaits = listOf(
                SignalWaitRecord(SignalWaitRef(WorkflowId("wf-legacy"), "approval"), "approve", null, SignalWaitStatus.WAITING),
            ),
        ).toDto()
        snapshot.header shouldBe null
        snapshot.steps[0].retryable shouldBe null
        snapshot.steps[0].errorMessage shouldBe null
        snapshot.steps[0].schemaHash shouldBe null
        snapshot.steps[0].updatedAt shouldBe null
        snapshot.steps[1].retryable shouldBe false
        snapshot.pendingTimers shouldBe emptyList()
        snapshot.openWaits[0].deadline shouldBe null
    }

    test("QueueItemRecord flattens every field — id unwrapped, status by name, lease triple as ISO") {
        val dto = QueueItemRecord(
            itemId = QueueItemId(9L),
            queueName = "emails",
            deduplicationKey = "dedup-1",
            workflowId = WorkflowId("emails-abc"),
            payload = """{"to":"a@b.c"}""",
            status = QueueItemStatus.RUNNING,
            leasedBy = "worker-3",
            leaseUntil = Instant.parse("2026-12-20T10:30:00Z"),
            enqueuedAt = Instant.parse("2026-12-20T10:00:00Z"),
            attempts = 2,
        ).toDto()
        dto.itemId shouldBe 9L
        dto.queueName shouldBe "emails"
        dto.deduplicationKey shouldBe "dedup-1"
        dto.workflowId shouldBe "emails-abc"
        dto.payload shouldBe """{"to":"a@b.c"}"""
        dto.status shouldBe "RUNNING"
        dto.leasedBy shouldBe "worker-3"
        dto.leaseUntil shouldBe "2026-12-20T10:30:00Z"
        dto.enqueuedAt shouldBe "2026-12-20T10:00:00Z"
        dto.attempts shouldBe 2
    }

    test("QueueItemRecord's optional fields render null when the backend has none") {
        val dto = QueueItemRecord(
            itemId = QueueItemId(1L),
            queueName = "emails",
            deduplicationKey = null,
            workflowId = WorkflowId("emails-abc"),
            payload = null,
            status = QueueItemStatus.PENDING,
            attempts = 0,
        ).toDto()
        dto.deduplicationKey shouldBe null
        dto.payload shouldBe null
        dto.leasedBy shouldBe null
        dto.leaseUntil shouldBe null
        dto.enqueuedAt shouldBe null
        dto.attempts shouldBe 0
    }

    test("PruneResult maps one field per journal table, verbatim counts") {
        val dto = PruneResult(
            prunedRuns = 2,
            stepsDeleted = 3,
            timersDeleted = 4,
            signalsDeleted = 5,
            signalWaitsDeleted = 6,
            sideEffectsDeleted = 7,
            queueItemsDeleted = 8,
            eventsDeleted = 9,
        ).toDto()
        dto.prunedRuns shouldBe 2
        dto.stepsDeleted shouldBe 3
        dto.timersDeleted shouldBe 4
        dto.signalsDeleted shouldBe 5
        dto.signalWaitsDeleted shouldBe 6
        dto.sideEffectsDeleted shouldBe 7
        dto.queueItemsDeleted shouldBe 8
        dto.eventsDeleted shouldBe 9
    }
})
