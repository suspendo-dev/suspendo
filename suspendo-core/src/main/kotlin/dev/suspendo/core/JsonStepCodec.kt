package dev.suspendo.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Default [StepCodec] backed by kotlinx.serialization JSON.
 *
 * Step results must be `@Serializable` (or have a built-in serializer).
 *
 * The default [Json] is strict but encodes defaults explicitly: a durable
 * journal should not silently omit fields — a missing field would decode to
 * whatever the *current* default is instead of the recorded value. Pass a
 * relaxed `Json` (e.g. `ignoreUnknownKeys = true`) to tolerate recorded
 * payloads from newer step result schemas (design notes, D10 workflow versioning: payload evolution via `@SerialName`/optional fields).
 */
public class JsonStepCodec(
    private val json: Json = Json { encodeDefaults = true },
) : StepCodec {

    override fun <T> encode(result: T?, serializer: KSerializer<T>): String? =
        result?.let { json.encodeToString(serializer, it) }

    override fun <T> decode(payload: String, serializer: KSerializer<T>): T =
        try {
            json.decodeFromString(serializer, payload)
        } catch (e: SerializationException) {
            throw PayloadDecodeException(
                "Malformed step payload (expected ${serializer.descriptor.serialName}): ${e.message}",
                e,
            )
        }
}
