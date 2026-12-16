package dev.suspendo.core

import kotlinx.serialization.descriptors.SerialDescriptor
import java.security.MessageDigest
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The per-step schema hash (design notes, D10 v2; issue #267): the SHA-256
 * fingerprint recorded with every `COMPLETED` step row.
 *
 * For typed steps the hash covers `(stepName, version, canonicalSerialDescriptorTree)`
 * — the compile-time-generated [SerialDescriptor], zero reflection, consistent
 * with D1; for untyped raw steps it covers `(stepName, version, "raw")`. The
 * hash is always of the **decoded shape**, never of the stored bytes: it is
 * computed from the descriptor (or the raw token) before any payload exists,
 * so a D13-wrapped payload (`{"dev.suspendo.raw.v1": ...}`) hashes identically
 * to an unwrapped one and a codec's wire formatting never participates in what
 * the hash identifies.
 *
 * The canonical rendering feeds length-prefixed tokens into one digest, so no
 * concatenation is ambiguous. Traversal records each descriptor's `serialName`,
 * [SerialDescriptor.kind], and nullability, then every indexed element's name,
 * optionality (`isElementOptional`), and child descriptor — the element's
 * nullability rides the child descriptor's own `isNullable`. Self-referential
 * (recursive) serializable types are cycle-safe: a descriptor already open on
 * the traversal path renders as a cycle marker instead of recursing, keeping
 * the hash finite and deterministic.
 */
internal object StepSchemaHash {

    /** The untyped-step shape token: a raw completion hashes `(stepName, version, "raw")`. */
    internal const val RAW_SHAPE: String = "raw"

    private const val ALGORITHM = "SHA-256"

    /** Renders a descriptor already open on the traversal path — the cycle-safe stop. */
    private const val CYCLE = "<cycle>"

    private val HEX = "0123456789abcdef".toCharArray()

    /** The raw completion's hash: SHA-256 over `(stepName, version, "raw")`. */
    internal fun ofRaw(stepName: String, version: Int): String =
        digest(stepName, version) { appendToken(RAW_SHAPE) }

    /**
     * The typed completion's hash: SHA-256 over `(stepName, version,` the canonical
     * rendering of [descriptor]`)` — computed before encoding, from the decoded shape.
     */
    internal fun ofDescriptor(stepName: String, version: Int, descriptor: SerialDescriptor): String =
        digest(stepName, version) {
            appendDescriptor(descriptor, Collections.newSetFromMap(IdentityHashMap<SerialDescriptor, Boolean>()))
        }

    /** Digests the canonical `(stepName, version, shape)` rendering into lowercase hex. */
    private inline fun digest(stepName: String, version: Int, shape: StringBuilder.() -> Unit): String {
        val canonical = StringBuilder()
        canonical.appendToken(stepName)
        canonical.appendToken(version.toString())
        canonical.shape()
        val bytes = MessageDigest.getInstance(ALGORITHM).digest(canonical.toString().toByteArray(Charsets.UTF_8))
        return buildString(bytes.size * 2) {
            for (byte in bytes) {
                append(HEX[(byte.toInt() ushr 4) and 0xF])
                append(HEX[byte.toInt() and 0xF])
            }
        }
    }

    private fun StringBuilder.appendDescriptor(descriptor: SerialDescriptor, open: MutableSet<SerialDescriptor>) {
        appendToken(descriptor.serialName)
        appendToken(descriptor.kind.toString())
        append(if (descriptor.isNullable) 'N' else 'n')
        append('(')
        for (index in 0 until descriptor.elementsCount) {
            appendToken(index.toString())
            appendToken(descriptor.getElementName(index))
            append(if (descriptor.isElementOptional(index)) 'O' else 'o')
            append('>')
            val child = descriptor.getElementDescriptor(index)
            if (open.add(child)) {
                appendDescriptor(child, open)
                open.remove(child)
            } else {
                appendToken(CYCLE)
            }
        }
        append(')')
    }

    /** One length-prefixed token — `name` and `payload` cannot bleed into each other. */
    private fun StringBuilder.appendToken(token: String) {
        append(token.length).append(':').append(token).append(';')
    }
}
