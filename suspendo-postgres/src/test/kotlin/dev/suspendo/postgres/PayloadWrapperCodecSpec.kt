package dev.suspendo.postgres

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

/**
 * Pure-JVM unit tests for the raw-payload wrapper codec (D13 amendment,
 * issues #173/#191): which stored texts count as a wrapper document and which
 * pass through untouched. Every user-payload column is unwrapped through
 * [unwrapRawPayload] on read, so a stored string that merely *resembles* the
 * wrapper must come back byte-identical — only a document this journal itself
 * writes ([wrapRawPayload], both the compact form and the jsonb-normalized
 * form Postgres stores) is a wrapper.
 */
class PayloadWrapperCodecSpec : FunSpec({

    val compact = "{\"$RAW_PAYLOAD_WRAPPER_KEY\":\"${java.util.Base64.getEncoder().encodeToString("hello".toByteArray())}\"}"
    val jsonbNormalized = "{\"$RAW_PAYLOAD_WRAPPER_KEY\": \"${java.util.Base64.getEncoder().encodeToString("hello".toByteArray())}\"}"

    test("a wrapped payload round-trips exactly through wrap and unwrap") {
        val payload = """{"amount": 42, "note": "héllo\nworld"}"""
        unwrapRawPayload(wrapRawPayload(payload)) shouldBe payload
    }

    test("both wrapper prefix forms unwrap: the compact write and the jsonb-normalized read") {
        unwrapRawPayload(compact) shouldBe "hello"
        unwrapRawPayload(jsonbNormalized) shouldBe "hello"
    }

    test("a prefix-shaped string without the closing suffix is not a wrapper and passes through") {
        val suffixless = "{\"$RAW_PAYLOAD_WRAPPER_KEY\": \"aGVsbG8=\""
        unwrapRawPayload(suffixless) shouldBe suffixless
    }

    test("a wrapper-shaped document whose body is not valid base64 passes through untouched") {
        val foreign = "{\"$RAW_PAYLOAD_WRAPPER_KEY\": \"not base64!!\"}"
        unwrapRawPayload(foreign) shouldBe foreign
    }

    test("text outside the wrapper shape passes through unchanged") {
        unwrapRawPayload("plain result") shouldBe "plain result"
        unwrapRawPayload("{}") shouldBe "{}"
        unwrapRawPayload("") shouldBe ""
    }
})
