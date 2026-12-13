package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.serializer

/**
 * Encodes typed step results into journal payloads and decodes them back.
 *
 * The journal stores opaque `String?` payloads on [StepOutcome.Completed]
 * (design notes, D3/D7); a codec is the translation layer between the
 * user-facing typed result of a step and that payload, so completed results
 * survive restarts and resume cross-process.
 *
 * Contract:
 * - `decode(encode(result, serializer), serializer) == result` for any
 *   encodable `result`;
 * - `encode(null, serializer)` produces `null` — a step that completed without
 *   a value is recorded as a payloadless completion;
 * - a payload that cannot be decoded into `T` fails with
 *   [PayloadDecodeException], never with a raw serializer exception;
 * - encoding failures (e.g. a result that does not match the passed
 *   [serializer]) are programmer errors and are not wrapped.
 *
 * Result types must be `@Serializable` (or have a built-in serializer); the
 * reified [encode]/[decode] helpers resolve the serializer from the
 * compile-time type and fail with a
 * [kotlinx.serialization.SerializationException] otherwise.
 */
public interface StepCodec {

    /**
     * Encodes a step result into the journal payload; `null` result encodes
     * to a `null` payload.
     */
    public fun <T> encode(result: T?, serializer: KSerializer<T>): String?

    /**
     * Decodes a recorded journal payload back into the typed step result.
     *
     * A `null` payload (step completed without a value) never reaches the
     * codec: callers narrow `StepOutcome.Completed.payload` with `?.let` and
     * treat the `null` case as a valueless completion. This keeps the return
     * type honest for steps with non-nullable results.
     *
     * @throws PayloadDecodeException if the payload is malformed for `T`.
     */
    public fun <T> decode(payload: String, serializer: KSerializer<T>): T
}

/**
 * A journal payload exists but cannot be decoded into the expected step
 * result type — corrupted journal content, or step result code that drifted
 * from recorded payloads.
 */
public class PayloadDecodeException(
    message: String,
    cause: Throwable,
) : SuspendoException(message, cause)

/**
 * [StepCodec] entry points with the serializer derived from the compile-time
 * type of the result. The result type must be `@Serializable` (or have a
 * built-in serializer).
 */
public inline fun <reified T> StepCodec.encode(result: T?): String? =
    encode(result, serializer())

public inline fun <reified T> StepCodec.decode(payload: String): T =
    decode(payload, serializer())

/**
 * Shared D7 null-payload decode rule across [WorkflowContext.step],
 * [SignalCall], [UpdateHandle.reply], and [Suspendo.pollEvent]: a non-null
 * [payload] decodes through [StepCodec.decode], while a `null` payload
 * succeeds only when [serializer] describes a nullable type
 * (`serializer.descriptor.isNullable`), throwing [PayloadDecodeException]
 * otherwise.
 */
@Suppress("UNCHECKED_CAST")
internal fun <T> StepCodec.decodePayload(
    payload: String?,
    serializer: KSerializer<T>,
    nullContext: () -> String,
): T = when {
    payload != null -> decode(payload, serializer)
    serializer.descriptor.isNullable -> null as T
    else -> {
        val context = nullContext()
        throw PayloadDecodeException(
            "$context with null payload, expected non-nullable ${serializer.descriptor.serialName}",
            IllegalStateException("null payload: $context"),
        )
    }
}
