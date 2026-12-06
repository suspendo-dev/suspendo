package dev.suspendo.test

import dev.suspendo.core.EventJournal
import dev.suspendo.core.Journal
import dev.suspendo.core.PayloadDecodeException
import dev.suspendo.core.Suspendo
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.util.UUID

/**
 * The canonical outbound-events contract (design notes D21) as a shared Kotest base:
 * every [EventJournal] backend (`InMemoryJournal`, `PostgresJournal`, `SqliteJournal`)
 * must satisfy these cases — the never-published `null`, the publish → poll round trip
 * through the D7 codec, latest-write-wins per `(workflowId, eventName)` with independent
 * names, the `after` change-detection bookmark, and replay idempotency (a replayed
 * invocation re-publishes onto the same row).
 *
 * Pruned-with-run is pinned by [AbstractRetentionJournalContract] (events join D20's
 * children list); the guard interplay and fail-fast posture are pinned at the engine
 * level by suspendo-core's `EventEngineSpec`.
 *
 * The bookmark cases deliberately assert only what **any** backend clock granularity
 * guarantees (SQLite writes epoch millis; Postgres `now()` is microsecond): a bookmark
 * set to a row's own publish instant filters that row out (`>`), a far-past bookmark
 * lets the latest row through, a far-future bookmark filters everything. The strict
 * "publish T1, then T2, poll after T1 → T2" shape needs clock separation and is pinned
 * on a virtual clock in the engine spec.
 *
 * Payload comparisons use the decoded value (D13) so normalizing backends
 * (Postgres `jsonb`) and verbatim backends (SQLite `TEXT`, in-memory) share one contract.
 * The payload contract is any `String?` (D13 amendment, issue #191): the two literal
 * round-trip cases pin that a plain-text payload, or one containing U+0000, is
 * published and polled back verbatim through the raw journal API (no decode).
 *
 * [newJournal] may return `null` when the backend is unavailable (e.g. no Docker daemon
 * for Postgres specs) — no cases register then. [countEventRows] is the optional
 * storage-level seam behind the replay-idempotency "row count stays 1" pin: `null`
 * (or a `null` answer) skips that assertion for backends without a raw row view.
 */
@Suppress("LongMethod") // single FunSpec contract registration block matching AbstractUpdateJournalContract
public abstract class AbstractEventJournalContract(
    newJournal: () -> Journal?,
    countEventRows: (suspend (Journal, WorkflowId, String) -> Int?)? = null,
) : FunSpec({

    val journal = newJournal()

    if (journal != null) {
        val j = journal
        val eventJournal = journal as EventJournal

        fun newWorkflow(tag: String): WorkflowId = WorkflowId("evt-$tag-${UUID.randomUUID()}")

        test("a name that was never published polls null — immediately, no wait") {
            Suspendo.pollEvent<String>(j, newWorkflow("absent"), "progress").shouldBeNull()
        }

        test("publish → poll round trip decodes the payload through the D7 codec") {
            val wf = newWorkflow("roundtrip")

            val record = eventJournal.publishEventRecord(wf, "progress", """"step-3-of-10"""")
            record.workflowId shouldBe wf
            record.eventName shouldBe "progress"

            val polled = Suspendo.pollEvent<String>(j, wf, "progress").shouldNotBeNull()
            polled.workflowId shouldBe wf
            polled.eventName shouldBe "progress"
            polled.payload shouldBe "step-3-of-10"
            polled.publishedAt shouldBe record.publishedAt
        }

        test("a published null decodes only into nullable types (the D7 null-payload rule)") {
            val wf = newWorkflow("null-payload")
            eventJournal.publishEventRecord(wf, "draft-url", null)

            Suspendo.pollEvent<String?>(j, wf, "draft-url").shouldNotBeNull().payload.shouldBeNull()
            shouldThrowExactly<PayloadDecodeException> {
                Suspendo.pollEvent<String>(j, wf, "draft-url")
            }
        }

        test("latest-write-wins: a re-published name overwrites; two names stay independent") {
            val wf = newWorkflow("lww")
            eventJournal.publishEventRecord(wf, "progress", """"1"""")
            eventJournal.publishEventRecord(wf, "progress", """"2"""")
            eventJournal.publishEventRecord(wf, "rate", "47")

            Suspendo.pollEvent<String>(j, wf, "progress").shouldNotBeNull().payload shouldBe "2"
            Suspendo.pollEvent<Int>(j, wf, "rate").shouldNotBeNull().payload shouldBe 47
        }

        test("the after bookmark filters reads: a row's own instant filters it out, far past admits the latest, far future filters all") {
            val wf = newWorkflow("bookmark")
            val first = eventJournal.publishEventRecord(wf, "progress", """"1"""")
            val farPast: Instant = first.publishedAt.minusSeconds(3_600)
            val farFuture: Instant = first.publishedAt.plusSeconds(3_600)

            // Nothing was published after the bookmark — nothing newer than it exists.
            Suspendo.pollEvent<String>(j, wf, "progress", after = first.publishedAt).shouldBeNull()

            eventJournal.publishEventRecord(wf, "progress", """"2"""")

            // A permissive bookmark admits the latest row; an over-strict one filters everything.
            Suspendo.pollEvent<String>(j, wf, "progress", after = farPast).shouldNotBeNull().payload shouldBe "2"
            Suspendo.pollEvent<String>(j, wf, "progress", after = farFuture).shouldBeNull()
            // No bookmark reads the latest row outright.
            Suspendo.pollEvent<String>(j, wf, "progress").shouldNotBeNull().payload shouldBe "2"
        }

        test("an event payload that is not JSON round-trips literally") {
            // D13 amendment (issue #191): the payload contract is any String?,
            // so a plain-text payload must publish and poll verbatim
            val wf = newWorkflow("non-json")
            val published = eventJournal.publishEventRecord(wf, "progress", EVT_NON_JSON_PAYLOAD)
            published.payload shouldBe EVT_NON_JSON_PAYLOAD
            eventJournal.pollLatestEvent(wf, "progress").shouldNotBeNull().payload shouldBe EVT_NON_JSON_PAYLOAD
        }

        test("an event payload containing U+0000 round-trips literally") {
            // U+0000 is unrepresentable in Postgres text/json — exact bytes back
            val wf = newWorkflow("nul")
            val published = eventJournal.publishEventRecord(wf, "raw", EVT_NUL_PAYLOAD)
            published.payload shouldBe EVT_NUL_PAYLOAD
            eventJournal.pollLatestEvent(wf, "raw").shouldNotBeNull().payload shouldBe EVT_NUL_PAYLOAD
        }

        test("replay idempotency: a replayed invocation re-publishes onto the same row") {
            val wf = newWorkflow("replay")
            suspend fun runBody(): String = Suspendo.workflow(wf, j) {
                step("prepare") { """"prepared"""" }
                publishEvent("progress", "one")
                "done"
            }

            runBody()
            val first = Suspendo.pollEvent<String>(j, wf, "progress").shouldNotBeNull()
            first.payload shouldBe "one"

            runBody() // the deterministic body re-executed on the same id (D21's idempotent resume)

            val second = Suspendo.pollEvent<String>(j, wf, "progress").shouldNotBeNull()
            second.payload shouldBe "one"
            countEventRows?.invoke(j, wf, "progress")?.let { rowCount -> rowCount shouldBe 1 }
        }
    }
})

private const val EVT_NON_JSON_PAYLOAD = "step 3 of 10 done"
private const val EVT_NUL_PAYLOAD = "before\u0000after"
