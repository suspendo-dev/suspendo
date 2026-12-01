package dev.suspendo.test

import dev.suspendo.core.StepOutcome
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import kotlinx.serialization.SerializationException

/**
 * Pins the semantic JSON payload matcher (design notes D13) used by
 * [AbstractJournalContract]: whitespace and key-order differences pass, while
 * semantic mismatches, wrong outcomes, null payloads, and invalid JSON fail.
 */
class SemanticJsonEqualitySpec : FunSpec({

    test("equivalent JSON with different whitespace and key order passes") {
        val normalizedByPostgres = StepOutcome.Completed("""{"amount": 42, "currency": "EUR"}""")
        normalizedByPostgres.shouldBeCompletedWithJson("""{"currency":"EUR","amount":42}""")
    }

    test("differing JSON values fail") {
        shouldThrow<AssertionError> {
            StepOutcome.Completed("""{"amount": 43}""").shouldBeCompletedWithJson("""{"amount":42}""")
        }
    }

    test("null or failed outcome fails") {
        shouldThrow<AssertionError> {
            (null as StepOutcome?).shouldBeCompletedWithJson("""{"amount":42}""")
        }
        shouldThrow<AssertionError> {
            StepOutcome.Failed("boom", retryable = false).shouldBeCompletedWithJson("""{"amount":42}""")
        }
    }

    test("null payload fails when expecting a JSON value") {
        shouldThrow<AssertionError> {
            StepOutcome.Completed(null).shouldBeCompletedWithJson("""{"amount":42}""")
        }
    }

    test("malformed non-JSON payload fails loudly") {
        shouldThrow<SerializationException> {
            StepOutcome.Completed("not json {").shouldBeCompletedWithJson("""{"amount":42}""")
        }
    }
})
