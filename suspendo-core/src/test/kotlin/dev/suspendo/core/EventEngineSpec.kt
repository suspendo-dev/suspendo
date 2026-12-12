package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.Serializable
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger

private class JournalWithoutEvents : Journal {
    override suspend fun lookup(ref: StepRef): StepOutcome? = null
    override suspend fun markRunning(ref: StepRef) = Unit
    override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) = Unit
    override suspend fun fail(ref: StepRef, outcome: StepOutcome.Failed) = Unit
    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? = null
}

/** Counts [Journal.touchWorkflowHeader] calls around a delegating journal. */
private class EventTouchCounter(
    private val delegate: InMemoryJournal,
) : Journal by delegate, EventJournal by delegate {

    val touches = AtomicInteger(0)

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        touches.incrementAndGet()
        return delegate.touchWorkflowHeader(workflowId)
    }
}

/**
 * Feeds [verdicts] to the engine's touch calls in order, then falls back to the
 * delegate — the scripted prune stand-in (the same seam [GuardedReplayStartSpec] pins
 * the D20 verdict matrix with).
 */
private class EventScriptedTouch(
    private val delegate: InMemoryJournal,
    private val verdicts: List<WorkflowHeaderTouch?>,
) : Journal by delegate, EventJournal by delegate {

    var consumedVerdicts = 0
        private set

    override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? {
        if (consumedVerdicts < verdicts.size) {
            return verdicts[consumedVerdicts++]
        }
        return delegate.touchWorkflowHeader(workflowId)
    }
}

@Serializable
private data class Progress(val done: Int, val of: Int)

/**
 * Engine semantics for D21 outbound workflow events:
 * - publish → poll round trip through the D7 codec, inside a step body or between steps
 *   (same mechanism — the journal write **is** the publish)
 * - latest-write-wins per (workflowId, name); **no duplicate-name registry** — the same
 *   name twice in one invocation is legal and the last write wins
 * - the `after` bookmark: a row's own publish instant filters it out; a later publish
 *   answers on the next poll (pinned with clock separation on a virtual clock)
 * - replay idempotency: a replayed invocation re-publishes to the same row, never duplicating
 * - guard interplay: a publish is admitted through the guarded replay start — a pruned
 *   mid-replay journal aborts with [WorkflowHistoryPrunedException] before it can publish;
 *   an ordinary first run still pays exactly one touch (a publish never bypasses it)
 * - fail-fast on a journal without [EventJournal], on both the workflow and the caller side
 */
@Suppress("LongMethod") // single FunSpec registration block matching SignalEngineSpec/UpdateEngineSpec
class EventEngineSpec : FunSpec({

    val start = Instant.parse("2026-01-01T00:00:00Z")
    val wfId = WorkflowId("order-1")

    test("publish → poll round trip decodes the payload; between steps is the same mechanism") {
        val journal = InMemoryJournal()
        val verdict = Suspendo.workflow(wfId, journal) {
            step("charge") { """{"paid":true}""" }
            publishEvent("progress", Progress(3, 10))
            "shipped"
        }

        verdict shouldBe "shipped"
        val polled = Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull()
        polled.payload shouldBe Progress(3, 10)
        polled.workflowId shouldBe wfId
        polled.eventName shouldBe "progress"
        polled.publishedAt.shouldNotBeNull()
    }

    test("latest-write-wins: the same name twice overwrites; two names stay independent; no duplicate-name registry") {
        val journal = InMemoryJournal()
        Suspendo.workflow(wfId, journal) {
            // no DuplicateStepException twin (D21): re-publishing a name is the primitive
            publishEvent("progress", Progress(1, 10))
            publishEvent("progress", Progress(2, 10))
            publishEvent("rate", 4.7)
        }

        Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull().payload shouldBe Progress(2, 10)
        Suspendo.pollEvent<Double>(journal, wfId, "rate").shouldNotBeNull().payload shouldBe 4.7
    }

    test("the after bookmark: the last observed instant filters its row; a later publish answers on the next poll") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal(clock)

        Suspendo.workflow(wfId, journal) { publishEvent("progress", Progress(1, 10)) }
        val first = Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull()

        // nothing newer than the bookmark yet
        Suspendo.pollEvent<Progress>(journal, wfId, "progress", after = first.publishedAt).shouldBeNull()

        clock.advanceBy(java.time.Duration.ofSeconds(10))
        Suspendo.workflow(wfId, journal) { publishEvent("progress", Progress(2, 10)) }

        Suspendo.pollEvent<Progress>(journal, wfId, "progress", after = first.publishedAt)
            .shouldNotBeNull().payload shouldBe Progress(2, 10)
        // the new row's own instant filters it out again — the bookmark moves forward
        val second = Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull()
        Suspendo.pollEvent<Progress>(journal, wfId, "progress", after = second.publishedAt).shouldBeNull()
    }

    test("a published null decodes only into nullable types (the D7 null-payload rule)") {
        val journal = InMemoryJournal()
        Suspendo.workflow(wfId, journal) { publishEvent("draft-url", null as String?) }

        Suspendo.pollEvent<String?>(journal, wfId, "draft-url").shouldNotBeNull().payload.shouldBeNull()
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.pollEvent<String>(journal, wfId, "draft-url")
        }
    }

    test("replay idempotency: a replayed invocation re-publishes the same value to the same row") {
        val clock = VirtualClock(startAt = start)
        val journal = InMemoryJournal(clock)
        var stepCalls = 0

        suspend fun runBody(): String = Suspendo.workflow(wfId, journal) {
            step("prepare") {
                stepCalls++
                """"prepared""""
            }
            publishEvent("progress", Progress(1, 10))
            "done"
        }

        runBody()
        val first = Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull()

        clock.advanceBy(java.time.Duration.ofSeconds(10))
        runBody() // crash + replay: the completed step is skipped, the body re-publishes

        val second = Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull()
        stepCalls shouldBe 1 // the replay skipped the journaled step
        second.payload shouldBe first.payload
        second.publishedAt.isAfter(first.publishedAt) shouldBe true // same row, refreshed by the backend clock
        Suspendo.pollEvent<Progress>(journal, wfId, "progress", after = first.publishedAt)
            .shouldNotBeNull().payload shouldBe first.payload
    }

    test("a publish in a replay whose journal was pruned mid-flight aborts before it can write") {
        val journal = InMemoryJournal()
        journal.markWorkflowFailed(wfId) // a header exists — the replay observes history
        val scripted = EventScriptedTouch(journal, verdicts = listOf(WorkflowHeaderTouch(0), null))

        val failure = runCatching {
            Suspendo.workflow(wfId, scripted) {
                publishEvent("e1", "one") // touch true — history observed, the publish writes
                publishEvent("e2", "two") // touch false — pruned mid-replay: abort, never write
            }
        }

        failure.exceptionOrNull().shouldBeInstanceOf<WorkflowHistoryPrunedException>()
        scripted.consumedVerdicts shouldBe 2
        // the admitted publish stays; the aborted one never landed
        Suspendo.pollEvent<String>(journal, wfId, "e1").shouldNotBeNull().payload shouldBe "one"
        Suspendo.pollEvent<String>(journal, wfId, "e2").shouldBeNull()
    }

    test("first-run touch economics unchanged: a publish-only first run pays exactly one touch") {
        val journal = InMemoryJournal()
        val counting = EventTouchCounter(journal)

        Suspendo.workflow(wfId, counting) {
            publishEvent("progress", Progress(1, 10))
            publishEvent("rate", 4.7)
        }

        // the sticky no-header verdict (D20): one touch admits both publishes
        counting.touches.get() shouldBe 1
        Suspendo.pollEvent<Progress>(journal, wfId, "progress").shouldNotBeNull().payload shouldBe Progress(1, 10)
    }

    test("fail-fast on a journal without EventJournal — publish and poll both refuse") {
        val bare = JournalWithoutEvents()

        val publishFailure = shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.workflow(wfId, bare) { publishEvent("progress", Progress(1, 10)) }
        }
        publishFailure.message shouldContain "does not implement EventJournal"

        val pollFailure = shouldThrowExactly<UnsupportedOperationException> {
            Suspendo.pollEvent<Progress>(bare, wfId, "progress")
        }
        pollFailure.message shouldContain "does not implement EventJournal"
    }
})
