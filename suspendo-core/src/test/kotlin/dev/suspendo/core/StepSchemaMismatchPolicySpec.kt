package dev.suspendo.core

import dev.suspendo.test.InMemoryJournal
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger as JulLogger

@Serializable
private data class MismatchReceipt(val id: String, val total: Int)

/**
 * Captures the engine logger's warnings through the JUL backend
 * (`System.getLogger` routes to JUL while no SLF4J provider is on the
 * test classpath) — the deterministic seam for asserting the structured
 * warning content without sleeping or scraping console output.
 */
// EmptyFunctionBlock: Handler's abstract flush/close have no buffered state to
// release — the capture appends straight into an in-memory list.
@Suppress("EmptyFunctionBlock")
private class WarningCapture : Handler() {
    val messages = mutableListOf<String>()
    override fun publish(record: LogRecord) {
        if (record.level == Level.WARNING) messages += record.message
    }
    override fun flush() {}
    override fun close() {}
}

private suspend fun <T> capturingWarnings(block: suspend () -> T): Pair<T, List<String>> {
    val capture = WarningCapture()
    val jul = JulLogger.getLogger("dev.suspendo.core")
    jul.level = Level.WARNING
    jul.addHandler(capture)
    try {
        return block() to capture.messages
    } finally {
        jul.removeHandler(capture)
    }
}

/**
 * The replay-time compatibility check (design notes, D10 v2; issue #268):
 * on the `COMPLETED` lookup branch the engine compares the journaled schema
 * hash (issue #267) with the hash the current code computes — both non-null —
 * and applies [SchemaMismatchPolicy] before any decode. Cross-backend
 * coverage is not required here (the check is engine-side, above the
 * journals); one real-Postgres end-to-end lives in suspendo-postgres.
 */
class StepSchemaMismatchPolicySpec : FunSpec({

    test("WARN_AND_CONTINUE warns once and continues with the decoded old-shape payload") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-warn")
        // slice 1's recording: the v1 run journals the old payload under the v1 hash
        Suspendo.workflow(wf, journal) {
            step<MismatchReceipt>("receipt", version = 1) { MismatchReceipt("old", 1) }
        }
        val events = mutableListOf<SchemaMismatchEvent>()
        val (result, warnings) = capturingWarnings {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.WARN_AND_CONTINUE,
                onSchemaMismatch = { events.add(it) },
            ) {
                step<MismatchReceipt>("receipt", version = 2) { MismatchReceipt("new", 2) } // replaying code, bumped to v2
            }
        }
        result shouldBe MismatchReceipt("old", 1) // the journaled old-shape value, decoded; block skipped
        events.shouldHaveSize(1)
        events[0].workflowId shouldBe wf
        events[0].stepName shouldBe "receipt"
        events[0].recordedHash shouldBe StepSchemaHash.ofDescriptor("receipt", 1, MismatchReceipt.serializer().descriptor)
        events[0].currentHash shouldBe StepSchemaHash.ofDescriptor("receipt", 2, MismatchReceipt.serializer().descriptor)
        events[0].policy shouldBe SchemaMismatchPolicy.WARN_AND_CONTINUE
        warnings.shouldHaveSize(1)
        warnings[0] shouldContain "wf-mm-warn"
        warnings[0] shouldContain "receipt"
        warnings[0] shouldContain events[0].recordedHash
        warnings[0] shouldContain events[0].currentHash
    }

    test("FAIL_FAST aborts with StepSchemaMismatchException before the codec decodes") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-fail")
        // seeded pre-bump row: a payload the current type cannot decode, under a
        // foreign hash — if the engine decoded first, this would be PayloadDecodeException
        journal.complete(StepRef(wf, "receipt"), StepOutcome.Completed("""{"legacy":true}""", "deadbeef"))
        val events = mutableListOf<SchemaMismatchEvent>()
        val executions = AtomicInteger(0)
        val thrown = shouldThrow<StepSchemaMismatchException> {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST,
                onSchemaMismatch = { events.add(it) },
            ) {
                step<MismatchReceipt>("receipt") { executions.incrementAndGet(); MismatchReceipt("x", 1) }
            }
        }
        thrown.workflowId shouldBe wf
        thrown.stepName shouldBe "receipt"
        thrown.recordedHash shouldBe "deadbeef"
        thrown.currentHash shouldBe StepSchemaHash.ofDescriptor("receipt", 1, MismatchReceipt.serializer().descriptor)
        thrown.schemaVersion shouldBe 1
        executions.get() shouldBe 0 // the block never ran — the mismatch fired before any work
        events.shouldHaveSize(1) // the counter hook fires before the exception is thrown
        events[0].policy shouldBe SchemaMismatchPolicy.FAIL_FAST
    }

    test("FAIL_FAST applies on the version-bump path even when the payload still decodes") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-fail-bump")
        Suspendo.workflow(wf, journal) {
            step<MismatchReceipt>("receipt", version = 1) { MismatchReceipt("v1", 1) }
        }
        val thrown = shouldThrow<StepSchemaMismatchException> {
            Suspendo.workflow(wf, journal, schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST) {
                step<MismatchReceipt>("receipt", version = 2) { MismatchReceipt("v2", 2) }
            }
        }
        thrown.recordedHash shouldBe StepSchemaHash.ofDescriptor("receipt", 1, MismatchReceipt.serializer().descriptor)
        thrown.currentHash shouldBe StepSchemaHash.ofDescriptor("receipt", 2, MismatchReceipt.serializer().descriptor)
        thrown.schemaVersion shouldBe 2
    }

    test("IGNORE proceeds silently — no warning; the counter event is the only signal") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-ignore")
        Suspendo.workflow(wf, journal) {
            step<MismatchReceipt>("receipt", version = 1) { MismatchReceipt("kept", 5) }
        }
        val events = mutableListOf<SchemaMismatchEvent>()
        val (result, warnings) = capturingWarnings {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.IGNORE,
                onSchemaMismatch = { events.add(it) },
            ) {
                step<MismatchReceipt>("receipt", version = 2) { MismatchReceipt("replaced", 6) }
            }
        }
        result shouldBe MismatchReceipt("kept", 5)
        warnings.shouldBeEmpty()
        events.shouldHaveSize(1)
        events[0].policy shouldBe SchemaMismatchPolicy.IGNORE
    }

    test("matching hashes decode normally — no event, no warning") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-match")
        Suspendo.workflow(wf, journal) {
            step<MismatchReceipt>("receipt") { MismatchReceipt("first", 1) }
        }
        val events = mutableListOf<SchemaMismatchEvent>()
        val (result, warnings) = capturingWarnings {
            Suspendo.workflow(wf, journal, onSchemaMismatch = { events.add(it) }) {
                step<MismatchReceipt>("receipt") { MismatchReceipt("second", 2) }
            }
        }
        result shouldBe MismatchReceipt("first", 1)
        warnings.shouldBeEmpty()
        events.shouldBeEmpty()
    }

    test("a NULL recorded hash — a pre-guardrail row — never mismatches, even under FAIL_FAST") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-null-recorded")
        journal.complete(StepRef(wf, "receipt"), StepOutcome.Completed("""{"id":"legacy","total":1}"""))
        val events = mutableListOf<SchemaMismatchEvent>()
        val (result, warnings) = capturingWarnings {
            Suspendo.workflow(
                wf, journal,
                schemaMismatchPolicy = SchemaMismatchPolicy.FAIL_FAST,
                onSchemaMismatch = { events.add(it) },
            ) {
                step<MismatchReceipt>("receipt") { MismatchReceipt("rerun", 9) }
            }
        }
        result shouldBe MismatchReceipt("legacy", 1)
        warnings.shouldBeEmpty()
        events.shouldBeEmpty()
    }

    test("the mismatch rule: NULL on either side never mismatches; both non-null and equal neither") {
        isSchemaMismatch(null, null) shouldBe false
        isSchemaMismatch(null, "current") shouldBe false
        isSchemaMismatch("recorded", null) shouldBe false
        isSchemaMismatch("same", "same") shouldBe false
        isSchemaMismatch("a", "b") shouldBe true
    }

    test("a raw step name previously recorded by a typed step mismatches too") {
        val journal = InMemoryJournal()
        val wf = WorkflowId("wf-mm-raw-drift")
        Suspendo.workflow(wf, journal) {
            step<String>("result") { "typed shape" } // records the (name, 1, descriptor) hash
        }
        val events = mutableListOf<SchemaMismatchEvent>()
        val (result, _) = capturingWarnings {
            Suspendo.workflow(wf, journal, onSchemaMismatch = { events.add(it) }) {
                step("result") { "raw shape" } // the raw hash is (name, 1, "raw") — differs
            }
        }
        result shouldBe "\"typed shape\"" // the recorded text returned verbatim, block skipped
        events.shouldHaveSize(1)
        events[0].recordedHash shouldBe StepSchemaHash.ofDescriptor("result", 1, String.serializer().descriptor)
        events[0].currentHash shouldBe StepSchemaHash.ofRaw("result", 1)
    }
})
