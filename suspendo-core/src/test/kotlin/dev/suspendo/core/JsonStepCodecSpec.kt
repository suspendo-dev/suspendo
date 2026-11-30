package dev.suspendo.core

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

@Serializable
private data class ChargeResult(val amount: Int, val currency: String)

@Serializable
private data class WithDefault(val id: Int, val tag: String = "none")

class JsonStepCodecSpec : FunSpec({

    val codec = JsonStepCodec()

    test("a typed result round-trips through its JSON payload") {
        val result = ChargeResult(amount = 2500, currency = "EUR")

        val payload = codec.encode(result)

        payload shouldBe """{"amount":2500,"currency":"EUR"}"""
        codec.decode<ChargeResult>(requireNotNull(payload)) shouldBe result
    }

    test("primitive results round-trip") {
        codec.decode<Int>(requireNotNull(codec.encode(42))) shouldBe 42
        codec.decode<String>(requireNotNull(codec.encode("ok"))) shouldBe "ok"
    }

    test("a null result encodes to a null payload") {
        codec.encode(null, String.serializer()) shouldBe null
    }

    test("a Unit result round-trips through a compact JSON payload") {
        // kotlinx encodes Unit as "{}" — opaque but stable, and it round-trips,
        // so steps without a meaningful result still journal their completion
        val payload = codec.encode(Unit)
        payload shouldBe "{}"
        codec.decode<Unit>(requireNotNull(payload)) shouldBe Unit
    }

    test("default values are encoded explicitly, not omitted") {
        // a durable journal must not silently drop fields: a missing field
        // would decode to whatever the current default is, not the recorded value
        codec.encode(WithDefault(id = 1)) shouldBe """{"id":1,"tag":"none"}"""
    }

    test("a malformed payload fails with a typed error, not a raw serializer exception") {
        val thrown = shouldThrow<PayloadDecodeException> {
            codec.decode<ChargeResult>("not-json")
        }

        thrown.message!!.startsWith(
            "Malformed step payload (expected dev.suspendo.core.ChargeResult)",
        ) shouldBe true
        thrown.cause.shouldBeInstanceOf<SerializationException>()
    }

    test("a payload that does not match the result schema fails with a typed error") {
        shouldThrow<PayloadDecodeException> {
            codec.decode<ChargeResult>("""{"amount":"many","currency":"EUR"}""")
        }
    }

    test("a payload with unknown keys fails by default and round-trips with a relaxed Json") {
        val drifted = """{"amount":2500,"currency":"EUR","legacy":"field"}"""

        shouldThrow<PayloadDecodeException> { codec.decode<ChargeResult>(drifted) }

        val relaxed = JsonStepCodec(Json { ignoreUnknownKeys = true })
        relaxed.decode<ChargeResult>(drifted) shouldBe ChargeResult(2500, "EUR")
    }
})
