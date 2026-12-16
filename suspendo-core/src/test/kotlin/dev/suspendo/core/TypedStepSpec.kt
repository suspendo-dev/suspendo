package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import dev.suspendo.test.VirtualClock
import io.kotest.assertions.throwables.shouldThrowExactly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.kotest.matchers.types.shouldBeSameInstanceAs
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.nullable
import kotlinx.serialization.json.Json
import kotlinx.serialization.serializer
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@Serializable
private data class TypedOrder(val id: String, val amountCents: Int, val currency: String = "EUR")

@Serializable
private data class TypedReceipt(val orderId: String, val confirmed: Boolean)

private class SpyStepCodec(
    private val delegate: StepCodec = JsonStepCodec(),
    private val onEncode: (() -> Unit)? = null,
) : StepCodec {
    var encodes: Int = 0
    var decodes: Int = 0
    override fun <T> encode(result: T?, serializer: KSerializer<T>): String? {
        encodes += 1; onEncode?.invoke(); return delegate.encode(result, serializer)
    }
    override fun <T> decode(payload: String, serializer: KSerializer<T>): T {
        decodes += 1; return delegate.decode(payload, serializer)
    }
}

private suspend fun seededFencedJournal(
    wf: WorkflowId,
    verdicts: List<WorkflowHeaderTouch?>,
    writes: AtomicInteger,
): Journal {
    val base = InMemoryJournal().apply {
        complete(StepRef(wf, "a"), StepOutcome.Completed("""{"id":"a","amountCents":1,"currency":"EUR"}"""))
        markWorkflowFailed(wf)
    }
    val queue = ArrayDeque(verdicts)
    return object : Journal by base {
        override suspend fun touchWorkflowHeader(workflowId: WorkflowId): WorkflowHeaderTouch? =
            if (queue.isEmpty()) base.touchWorkflowHeader(workflowId) else queue.removeFirst()
        override suspend fun markRunning(ref: StepRef) { writes.incrementAndGet(); base.markRunning(ref) }
        override suspend fun complete(ref: StepRef, outcome: StepOutcome.Completed) {
            writes.incrementAndGet(); base.complete(ref, outcome)
        }
    }
}

private fun <A> identity(value: A): A = value
private fun <A> emptyFirst(): A? = emptyList<A>().firstOrNull()

/** Contract coverage for typed [WorkflowContext.step] overloads over [StepCodec] (D23 part 2; #254). */
class TypedStepSpec : FunSpec({

    test("round-trips data classes, primitives, collections, and Unit through JSON payloads") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-typed-roundtrip")
        Suspendo.workflow(wf, journal) {
            step<TypedOrder>("order") { TypedOrder("o-1", 2500) } shouldBe TypedOrder("o-1", 2500, "EUR")
            step<Int>("count") { 42 } shouldBe 42
            step<Long>("big") { 9_000_000_000L } shouldBe 9_000_000_000L
            step<Boolean>("ok") { true } shouldBe true
            step<Double>("rate") { 1.5 } shouldBe 1.5
            step<String>("label") { "hello" } shouldBe "hello"
            step<List<Int>>("items") { listOf(1, 2, 3) } shouldBe listOf(1, 2, 3)
            step<Unit>("notify") { } shouldBe Unit
        }
        journal
            .lookup(StepRef(wf, "order"))
            .shouldBeInstanceOf<StepOutcome.Completed>()
            .payload shouldBe """{"id":"o-1","amountCents":2500,"currency":"EUR"}"""
        journal.lookup(StepRef(wf, "count")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "42"
        journal.lookup(StepRef(wf, "label")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "\"hello\""
        journal.lookup(StepRef(wf, "items")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "[1,2,3]"
        journal.lookup(StepRef(wf, "notify")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "{}"
    }

    test("first run returns codec-decoded value and replay short-circuits without re-running block") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-typed-replay")
        val codec = SpyStepCodec()
        val produced = TypedOrder("o-2", 990)
        var orderRuns = 0
        var unitRuns = 0
        val first = Suspendo.workflow(wf, journal) {
            step<Unit>("unit-step", codec = codec) { unitRuns += 1 }
            step<TypedOrder>("order-step", codec = codec) { orderRuns += 1; produced }
        }
        first shouldBe produced
        first shouldNotBeSameInstanceAs produced
        codec.encodes shouldBe 2
        codec.decodes shouldBe 2

        val replayed = Suspendo.workflow(wf, journal) {
            step<Unit>("unit-step", codec = codec) { unitRuns += 1 } shouldBe Unit
            step<TypedOrder>("order-step", codec = codec) { orderRuns += 1; TypedOrder("fresh", 0) }
        }
        replayed shouldBe produced
        orderRuns shouldBe 1
        unitRuns shouldBe 1
        codec.encodes shouldBe 2
        codec.decodes shouldBe 4
    }

    test("explicit-serializer and codec-selected overloads work positionally and with named arguments") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-typed-explicit")
        val custom = JsonStepCodec(Json { encodeDefaults = true; ignoreUnknownKeys = true })
        Suspendo.workflow(wf, journal) {
            step("pos", TypedOrder.serializer(), 5.seconds, RetryPolicy.none) { TypedOrder("p-1", 10) } shouldBe
                TypedOrder("p-1", 10)
            step("named", serializer = TypedOrder.serializer(), codec = custom) { TypedOrder("n-1", 20) } shouldBe
                TypedOrder("n-1", 20)
            step("by-codec", codec = custom) { TypedOrder("c-1", 30) } shouldBe TypedOrder("c-1", 30)
            step("nullable-ser", TypedOrder.serializer().nullable) { null }.shouldBeNull()
        }
        journal.lookup(StepRef(wf, "nullable-ser")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe null
    }

    test("nullable T? round-trips null and non-null values and replays null without re-executing") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-typed-nullable")
        var nullRuns = 0
        var presentRuns = 0
        Suspendo.workflow(wf, journal) {
            step<TypedOrder?>("find-none") { nullRuns += 1; null }.shouldBeNull()
            step<TypedOrder?>("find-some") { presentRuns += 1; TypedOrder("f-1", 50) } shouldBe TypedOrder("f-1", 50)
        }
        journal.lookup(StepRef(wf, "find-none")).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe null
        Suspendo.workflow(wf, journal) {
            step<TypedOrder?>("find-none") { nullRuns += 1; TypedOrder("never", 0) }.shouldBeNull()
            step<TypedOrder?>("find-some") { presentRuns += 1; null } shouldBe TypedOrder("f-1", 50)
        }
        nullRuns shouldBe 1
        presentRuns shouldBe 1
    }

    test("null or malformed journal payload throws PayloadDecodeException for non-nullable T without running block") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-typed-decode-error")
        journal.complete(StepRef(wf, "null-reified"), StepOutcome.Completed(null))
        journal.complete(StepRef(wf, "null-explicit"), StepOutcome.Completed(null))
        journal.complete(StepRef(wf, "raw-drift"), StepOutcome.Completed("plain-text"))
        journal.complete(StepRef(wf, "malformed"), StepOutcome.Completed("{bad"))
        var ran = false
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wf, journal) { step<TypedOrder>("null-reified") { ran = true; TypedOrder("x", 1) } }
        }.message.shouldContain("null-reified")
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wf, journal) { step("null-explicit", TypedOrder.serializer()) { ran = true; TypedOrder("x", 1) } }
        }
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wf, journal) { step<String>("raw-drift") { ran = true; "never" } }
        }
        shouldThrowExactly<PayloadDecodeException> {
            Suspendo.workflow(wf, journal) { step<TypedOrder>("malformed") { ran = true; TypedOrder("x", 1) } }
        }
        ran shouldBe false
    }

    test("duplicate step names fail fast across raw and typed overloads and encode failures follow retry policy") {
        val journal = InMemoryJournal()
        shouldThrowExactly<DuplicateStepException> {
            Suspendo.workflow(WorkflowId("wf-typed-dup-1"), journal) { step("shared") { "raw" }; step<Int>("shared") { 1 } }
        }
        shouldThrowExactly<DuplicateStepException> {
            Suspendo.workflow(WorkflowId("wf-typed-dup-2"), journal) { step<Int>("dup") { 1 }; step<Int>("dup") { 2 } }
        }
        val boom = IllegalStateException("encode-boom")
        var encodeAttempts = 0
        val flakyCodec = SpyStepCodec(onEncode = { if (++encodeAttempts == 1) throw boom })
        Suspendo.workflow(WorkflowId("wf-typed-encode-retry"), journal, delay = {}) {
            step<TypedOrder>("enc", retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 2), codec = flakyCodec) {
                TypedOrder("e-1", 100)
            }
        } shouldBe TypedOrder("e-1", 100)
        encodeAttempts shouldBe 2
        val failWf = WorkflowId("wf-typed-encode-fail")
        shouldThrowExactly<IllegalStateException> {
            Suspendo.workflow(failWf, journal) {
                step<TypedOrder>("enc-once", codec = SpyStepCodec(onEncode = { throw boom })) { TypedOrder("e-2", 200) }
            }
        }.shouldBeSameInstanceAs(boom)
        journal.lookup(StepRef(failWf, "enc-once")) shouldBe StepOutcome.Failed("encode-boom", retryable = false, attempt = 1)
    }

    test("retry, timeout, external cancellation, yield, prune guard, and run fence match raw step") {
        val journal = InMemoryJournal()
        val delays = mutableListOf<kotlin.time.Duration>()
        var attempts = 0
        Suspendo.workflow(WorkflowId("wf-typed-retry"), journal, delay = { delays += it }) {
            step<TypedOrder>("charge", retry = RetryPolicy.fixed(50.milliseconds, maxAttempts = 3)) {
                if (++attempts < 2) error("transient")
                TypedOrder("r-1", 500)
            }
        } shouldBe TypedOrder("r-1", 500)
        delays shouldBe listOf(50.milliseconds)
        shouldThrowExactly<StepRetriesExhaustedException> {
            Suspendo.workflow(WorkflowId("wf-typed-exhausted"), journal, delay = {}) {
                step<TypedOrder>("fail", retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 2)) { error("always") }
            }
        }.causes.size shouldBe 2
        runTest {
            var calls = 0
            Suspendo.workflow(WorkflowId("wf-typed-timeout"), journal, delay = {}) {
                step<TypedOrder>("slow", timeout = 500.milliseconds, retry = RetryPolicy.fixed(10.milliseconds, maxAttempts = 2)) {
                    if (++calls == 1) delay(10.seconds)
                    TypedOrder("t-1", 700)
                }
            } shouldBe TypedOrder("t-1", 700)
            calls shouldBe 2
            shouldThrowExactly<StepTimedOutException> {
                Suspendo.workflow(WorkflowId("wf-typed-timeout-once"), journal) {
                    step<TypedOrder>("slow-once", timeout = 100.milliseconds) { delay(10.seconds); TypedOrder("never", 0) }
                }
            }
        }
        val cancelled = CancellationException("stop")
        shouldThrowExactly<CancellationException> {
            Suspendo.workflow(WorkflowId("wf-typed-cancel"), journal) { step<TypedOrder>("c") { throw cancelled } }
        }.shouldBeSameInstanceAs(cancelled)
        journal.lookup(StepRef(WorkflowId("wf-typed-cancel"), "c")).shouldBeNull()
        shouldThrowExactly<WorkflowYieldedException> {
            Suspendo.workflow(WorkflowId("wf-typed-yield"), journal, clock = VirtualClock(Instant.ofEpochSecond(0))) {
                step<TypedOrder>("y") { delayUntil("sleep", Duration.ofSeconds(30)); TypedOrder("after", 1) }
            }
        }
        journal.lookup(StepRef(WorkflowId("wf-typed-yield"), "y")).shouldBeNull()

        val prunedWrites = AtomicInteger(0)
        val wfPruned = WorkflowId("wf-typed-pruned")
        var ranAfterGuard = false
        shouldThrowExactly<WorkflowHistoryPrunedException> {
            Suspendo.workflow(wfPruned, seededFencedJournal(wfPruned, listOf(WorkflowHeaderTouch(0), null), prunedWrites)) {
                step<TypedOrder>("a") { TypedOrder("a", 1) }
                step<TypedOrder>("b") { ranAfterGuard = true; TypedOrder("b", 2) }
            }
        }
        val fencedWrites = AtomicInteger(0)
        val wfFenced = WorkflowId("wf-typed-fenced")
        val verdicts = listOf(WorkflowHeaderTouch(0), WorkflowHeaderTouch(1), WorkflowHeaderTouch(1))
        shouldThrowExactly<WorkflowFenceChangedException> {
            Suspendo.workflow(wfFenced, seededFencedJournal(wfFenced, verdicts, fencedWrites)) {
                step<TypedOrder>("a") { TypedOrder("a", 1) }
                step<TypedOrder>("b") { ranAfterGuard = true; TypedOrder("b", 2) }
            }
        }
        ranAfterGuard shouldBe false
        prunedWrites.get() shouldBe 0
        fencedWrites.get() shouldBe 0
    }

    test("all existing raw step call shapes keep binding to the raw String? overload") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-raw-shapes")
        val fn: suspend () -> String? = { "raw" }
        Suspendo.workflow(wf, journal) {
            val s1 = step("s1") { "raw" }
            step("s2") { "raw" }
            val s3 = step("s3") { null }
            step("s4") { null }
            step("s5", 5.seconds) { "raw" }
            step("s6", 5.seconds, RetryPolicy.none) { "raw" }
            step("s7", timeout = 5.seconds) { "raw" }
            step("s8", retry = RetryPolicy.none) { "raw" }
            step("s9", timeout = 5.seconds, retry = RetryPolicy.none) { "raw" }
            step(name = "s10", block = { "raw" })
            step("s11", block = fn)
            step("s12", 5.seconds, RetryPolicy.none, fn)
            step("s13") { identity("raw") }
            step("s14") { emptyFirst() }
            val s15: String? = step("s15") { if (s1 != null) "raw" else null }
            s1 shouldBe "raw"; s3.shouldBeNull(); s15 shouldBe "raw"
        }
        for (name in listOf("s1", "s2", "s5", "s6", "s7", "s8", "s9", "s10", "s11", "s12", "s13", "s15")) {
            journal.lookup(StepRef(wf, name)).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe "raw"
        }
        for (name in listOf("s3", "s4", "s14")) {
            journal.lookup(StepRef(wf, name)).shouldBeInstanceOf<StepOutcome.Completed>().payload shouldBe null
        }
    }

    test("typed step<R> composes directly with Suspendo.enqueueAndAwait<P, R> and enqueueAndAwaitOrNull<P, R>") {
        val journal = InMemoryJournal()
        val custom = JsonStepCodec(Json { encodeDefaults = true; ignoreUnknownKeys = true })
        val poller = QueuePoller(
            journal = journal,
            queues = listOf(
                QueueSpec<TypedOrder>("orders", 2) { o -> step<TypedReceipt>("receipt") { TypedReceipt(o.id, true) } },
                QueueSpec<TypedOrder>("orders-custom", 1, codec = custom) { o ->
                    step<TypedReceipt>("receipt", codec = custom) { TypedReceipt(o.id, false) }
                },
                QueueSpec<TypedOrder>("orders-null", 1) { _ -> step<TypedReceipt?>("receipt") { null } },
            ),
        )
        Suspendo.enqueueAndAwait(
            journal, "orders", TypedOrder("o-7", 1200), serializer<TypedOrder>(),
            resultStepName = "receipt", resultSerializer = serializer<TypedReceipt>(),
            pollInterval = Duration.ofMillis(10), delay = { poller.pollOnce() },
        ) shouldBe TypedReceipt("o-7", confirmed = true)
        val enqueuedCustom = Suspendo.enqueue(
            journal, "orders-custom", TypedOrder("o-8", 300), deduplicationKey = "k-8", codec = custom,
        ).shouldBeInstanceOf<EnqueueResult.Accepted>()
        poller.pollOnce()
        Suspendo.enqueueAndAwaitOrNull<TypedOrder, TypedReceipt>(
            journal, "orders-custom", TypedOrder("o-8", 300), timeout = Duration.ofSeconds(1),
            resultStepName = "receipt", deduplicationKey = "k-8", codec = custom,
        ) shouldBe TypedReceipt("o-8", confirmed = false)
        journal
            .lookup(StepRef(enqueuedCustom.workflowId, "receipt"))
            .shouldBeInstanceOf<StepOutcome.Completed>()
            .payload shouldBe """{"orderId":"o-8","confirmed":false}"""
        Suspendo.enqueueAndAwait(
            journal, "orders-null", TypedOrder("o-9", 0), serializer<TypedOrder>(),
            resultStepName = "receipt", resultSerializer = serializer<TypedReceipt>(),
            pollInterval = Duration.ofMillis(10), delay = { poller.pollOnce() },
        ).shouldBeNull()
    }
})
