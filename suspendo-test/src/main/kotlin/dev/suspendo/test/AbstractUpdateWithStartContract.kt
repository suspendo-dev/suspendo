package dev.suspendo.test

import dev.suspendo.core.Journal
import dev.suspendo.core.SendUpdateWithStartResult
import dev.suspendo.core.SignalStatus
import dev.suspendo.core.StepRef
import dev.suspendo.core.Suspendo
import dev.suspendo.core.UpdateJournal
import dev.suspendo.core.UpdateReplyLookup
import dev.suspendo.core.WorkflowId
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * The canonical update-with-start contract (design notes, D24 part 2) as a shared Kotest
 * base: every [UpdateJournal] backend (`InMemoryJournal`, `PostgresJournal`,
 * `SqliteJournal`) must satisfy these cases —
 *
 * 1. **start** — a headerless id claims the `RUNNING` header and inserts the `PENDING`
 *    update in one transaction, and the caller-carried body runs in-process: its first
 *    `awaitUpdate` consumes the just-inserted row synchronously (the reply is already
 *    durable when the entry returns — no poller round trip);
 * 2. **buffered** — a `RUNNING` header buffers byte-for-byte D19 and the carried body
 *    never runs;
 * 3. **reject** — terminal headers (`COMPLETED`/`FAILED`) answer the typed
 *    [SendUpdateWithStartResult.WorkflowAlreadyTerminal] without inserting rows;
 * 4. **duplicate** — the D19 keyed dedup spans the start arm: a retried start after the
 *    first body's crash returns [SendUpdateWithStartResult.Duplicate] onto the original
 *    update and cannot double-start;
 * 5. **the start race** — two concurrent starts on a fresh id: exactly one `Started`,
 *    the loser reducing to `Buffered` (distinct keys) or `Duplicate` (a shared key), the
 *    body run exactly once;
 * 6. **the prune boundary** — what the transaction order makes true: a claimed
 *    `RUNNING` header is prune-invisible (the D20 terminal-only selection), while an
 *    observed-terminal rejection followed by the prune re-frees the id for a clean
 *    start on retry.
 *
 * Subclasses supply [newJournal] (returning `null` when the backend is unavailable,
 * e.g. Docker absent — a fresh journal per test, so the prune counts stay global-safe),
 * [markTerminal] (the backend's header-finalization lever), and [ageHeaders] — the
 * backend-specific way to make headers older than a duration as judged by the backend's
 * own clock, exactly like [AbstractRunStartVsPruneContract].
 */
@Suppress("LongMethod") // single FunSpec contract registration block matching AbstractUpdateJournalContract
public abstract class AbstractUpdateWithStartContract(
    private val newJournal: () -> Journal?,
    private val markTerminal: suspend (Journal, WorkflowId, Boolean) -> Unit,
    private val ageHeaders: suspend (Collection<WorkflowId>, Duration) -> Unit,
) : FunSpec() {

    init {
        if (newJournal() != null) {

            test("start claims the header and the carried body consumes the update synchronously in-process") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal
                val wf = newWorkflow("start")
                var consumed: String? = null

                val started = Suspendo.sendUpdateWithStart(journal, wf, "manager-approval", "approved") {
                    consumed = awaitUpdate<String>("manager-approval")
                    replyUpdate("manager-approval", "noted:$consumed")
                }

                started.shouldBeInstanceOf<SendUpdateWithStartResult.Started>()
                started.handle.updateId shouldBe started.updateId
                consumed shouldBe "approved"
                // The synchronous in-process consumption left the reply durable the
                // moment the entry returned — no poller round trip, no yield, nothing
                // parked in the caller's process.
                val replied = updates.lookupUpdateReply(started.updateId)
                    .shouldBeInstanceOf<UpdateReplyLookup.Replied>()
                replied.record.replyPayload shouldBe "\"noted:approved\""
                // The claimed header row exists — RUNNING, the prune-excluded status.
                journal.touchWorkflowHeader(wf).shouldNotBeNull()
            }

            test("buffered: a RUNNING header buffers byte-for-byte D19 and the carried body never runs") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal
                val wf = newWorkflow("buffered")
                journal.markRunning(StepRef(wf, "seed")) // the header is RUNNING, the run awaits nothing

                var bodyRan = false
                val buffered = Suspendo.sendUpdateWithStart(journal, wf, "work", UPD_PAYLOAD) { bodyRan = true }

                buffered.shouldBeInstanceOf<SendUpdateWithStartResult.Buffered>()
                buffered.handle.updateId shouldBe buffered.updateId
                bodyRan shouldBe false
                val rows = updates.listSignals(wf, "work")
                rows.size shouldBe 1
                rows.single().status shouldBe SignalStatus.PENDING
            }

            test("reject: terminal headers answer WorkflowAlreadyTerminal without inserting a row") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal

                val completedWf = newWorkflow("terminal-completed")
                markTerminal(journal, completedWf, true)
                var completedBodyRan = false
                val onCompleted = Suspendo.sendUpdateWithStart(journal, completedWf, "work", UPD_PAYLOAD) {
                    completedBodyRan = true
                }
                onCompleted shouldBe SendUpdateWithStartResult.WorkflowAlreadyTerminal(completedWf)
                completedBodyRan shouldBe false
                updates.listSignals(completedWf) shouldBe emptyList()

                val failedWf = newWorkflow("terminal-failed")
                markTerminal(journal, failedWf, false)
                var failedBodyRan = false
                val onFailed = Suspendo.sendUpdateWithStart(journal, failedWf, "work", UPD_PAYLOAD) {
                    failedBodyRan = true
                }
                onFailed shouldBe SendUpdateWithStartResult.WorkflowAlreadyTerminal(failedWf)
                failedBodyRan shouldBe false
                updates.listSignals(failedWf) shouldBe emptyList()
            }

            test("duplicate: a retried start after the first body's crash cannot double-start") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal
                val wf = newWorkflow("crash-retry")

                // The start transaction committed (header RUNNING, update PENDING), then
                // the carried body died mid-run — the D24-accepted inert shape.
                val crashed = runCatching {
                    Suspendo.sendUpdateWithStart(journal, wf, "work", UPD_PAYLOAD, idempotencyKey = "evt-1") {
                        step("boom") { error("caller died after commit") }
                    }
                }
                crashed.exceptionOrNull().shouldBeInstanceOf<IllegalStateException>()
                val seeded = updates.listSignals(wf, "work")
                seeded.size shouldBe 1
                val originalId = seeded.single().signalId

                var retryBodyRan = false
                val retry = Suspendo.sendUpdateWithStart(journal, wf, "work", UPD_PAYLOAD, idempotencyKey = "evt-1") {
                    retryBodyRan = true
                }

                retry.shouldBeInstanceOf<SendUpdateWithStartResult.Duplicate>()
                retry.updateId shouldBe originalId
                retry.handle.updateId shouldBe originalId
                retryBodyRan shouldBe false
                // The original row is untouched — no duplicate insert, no double-start.
                updates.listSignals(wf, "work").single().signalId shouldBe originalId
            }

            test("race: exactly one of two concurrent starts claims a fresh id — the loser buffers") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal
                val wf = newWorkflow("race-distinct")
                val bodies = AtomicInteger(0)

                val outcomes = coroutineScope {
                    (1..2).map { n ->
                        async {
                            Suspendo.sendUpdateWithStart(journal, wf, "work", """{"n":$n}""", idempotencyKey = "k$n") {
                                bodies.incrementAndGet()
                            }
                        }
                    }.map { it.await() }
                }

                outcomes.filterIsInstance<SendUpdateWithStartResult.Started>().size shouldBe 1
                outcomes.filterIsInstance<SendUpdateWithStartResult.Buffered>().size shouldBe 1
                // Two racing starts cannot double-run the body (D24's race wording).
                bodies.get() shouldBe 1
                updates.listSignals(wf, "work").size shouldBe 2
            }

            test("race with a shared idempotency key: the loser duplicates onto the winner's update") {
                val journal = checkNotNull(newJournal())
                val updates = journal as UpdateJournal
                val wf = newWorkflow("race-keyed")
                val bodies = AtomicInteger(0)

                val outcomes = coroutineScope {
                    (1..2).map { n ->
                        async {
                            Suspendo.sendUpdateWithStart(journal, wf, "work", """{"n":$n}""", idempotencyKey = "evt-1") {
                                bodies.incrementAndGet()
                            }
                        }
                    }.map { it.await() }
                }

                val started = outcomes.filterIsInstance<SendUpdateWithStartResult.Started>().single()
                val duplicate = outcomes.filterIsInstance<SendUpdateWithStartResult.Duplicate>().single()
                duplicate.updateId shouldBe started.updateId
                bodies.get() shouldBe 1
                updates.listSignals(wf, "work").size shouldBe 1
            }

            test("prune boundary: a claimed RUNNING header is prune-invisible; a pruned id starts clean") {
                val journal = checkNotNull(newJournal())
                val retention = UPDATE_WITH_START_RETENTION

                // The claimed header is RUNNING — the D20 terminal-only selection can
                // never delete it, whatever its age.
                val startedWf = newWorkflow("prune-running")
                Suspendo.sendUpdateWithStart(journal, startedWf, "work", UPD_PAYLOAD) { Unit }
                ageHeaders(listOf(startedWf), retention)
                Suspendo.prune(journal, retention, batchSize = 10).prunedRuns shouldBe 0
                journal.touchWorkflowHeader(startedWf).shouldNotBeNull()

                // The rejection observes the terminal header; once the prune removes it,
                // the same id is a fresh id — the re-invocation is a clean start.
                val rejectedWf = newWorkflow("prune-retry")
                markTerminal(journal, rejectedWf, true)
                Suspendo.sendUpdateWithStart(journal, rejectedWf, "work", UPD_PAYLOAD) { Unit }
                    .shouldBeInstanceOf<SendUpdateWithStartResult.WorkflowAlreadyTerminal>()
                ageHeaders(listOf(rejectedWf), retention)
                Suspendo.prune(journal, retention, batchSize = 10).prunedRuns shouldBe 1
                Suspendo.sendUpdateWithStart(journal, rejectedWf, "work", UPD_PAYLOAD) { Unit }
                    .shouldBeInstanceOf<SendUpdateWithStartResult.Started>()
            }
        }
    }

    /** Unique workflow ids keep the backends' shared journals (and prune scans) test-local. */
    private fun newWorkflow(tag: String): WorkflowId = WorkflowId("uws-$tag-${UUID.randomUUID()}")

    public companion object {
        /** The retention window every contract test ages its runs past. */
        public val UPDATE_WITH_START_RETENTION: Duration = Duration.ofHours(1)
    }
}

private const val UPD_PAYLOAD = """{"question":"approve?","amount":42}"""
