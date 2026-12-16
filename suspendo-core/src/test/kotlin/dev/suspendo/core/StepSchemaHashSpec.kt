package dev.suspendo.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldMatch
import kotlinx.serialization.Serializable

@Serializable
private data class Order(val id: String, val amount: Int)

@Serializable
private data class OrderWithDefaultedNote(val id: String, val amount: Int, val note: String = "none")

@Serializable
private data class OrderWithRequiredNote(val id: String, val amount: Int, val note: String)

@Serializable
private data class OrderWithNullableAmount(val id: String, val amount: Int?)

@Serializable
private data class OrderWithRenamedId(val orderId: String, val amount: Int)

@Serializable
private data class TreeNode(val name: String, val child: TreeNode? = null)

/**
 * The schema-hash hasher itself (design notes, D10 v2; issue #267): SHA-256
 * over `(stepName, version, canonicalSerialDescriptorTree)` for typed shapes
 * and `(stepName, version, "raw")` for raw steps — deterministic, sensitive to
 * every axis of the decoded shape, cycle-safe for recursive types.
 */
class StepSchemaHashSpec : FunSpec({

    test("the hash is a stable SHA-256 fingerprint for a known shape") {
        // the canary pins the canonical rendering: any change to the hashing
        // scheme is a deliberate, recorded change (every stored hash moves)
        StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
            .shouldBe("8dc78d7b9e71ba28b53d3fad4bc251b9ededd6de273d385c138c84eea92ffa8b")
    }

    test("the hash is 64 lowercase hex characters") {
        StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
            .shouldMatch("[0-9a-f]{64}")
    }

    test("the hash is deterministic across invocations") {
        val first = StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
        val second = StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
        first shouldBe second
    }

    test("the step name participates in the hash") {
        val descriptor = Order.serializer().descriptor
        StepSchemaHash.ofDescriptor("fetch", 1, descriptor)
            .shouldNotBe(StepSchemaHash.ofDescriptor("reserve", 1, descriptor))
    }

    test("a version bump changes the hash") {
        val descriptor = Order.serializer().descriptor
        StepSchemaHash.ofDescriptor("fetch", 1, descriptor)
            .shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 2, descriptor))
    }

    test("the raw shape token is deterministic and distinct from a typed shape") {
        val raw = StepSchemaHash.ofRaw("fetch", 1)
        raw shouldBe StepSchemaHash.ofRaw("fetch", 1)
        raw.shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor))
        raw.shouldNotBe(StepSchemaHash.ofRaw("reserve", 1))
        raw.shouldNotBe(StepSchemaHash.ofRaw("fetch", 2))
    }

    test("an added field changes the hash") {
        val base = StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
        val widened = StepSchemaHash.ofDescriptor("fetch", 1, OrderWithDefaultedNote.serializer().descriptor)
        base.shouldNotBe(widened)
    }

    test("an added defaulted field changes the hash even though the wire JSON is identical") {
        // the D10 v2 false-positive analysis: descriptor drift is observed even
        // when the wire format is not — that is what the hash identifies
        val defaulted = StepSchemaHash.ofDescriptor("fetch", 1, OrderWithDefaultedNote.serializer().descriptor)
        defaulted.shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 1, OrderWithRequiredNote.serializer().descriptor))
        defaulted.shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor))
    }

    test("a nullability change changes the hash") {
        StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
            .shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 1, OrderWithNullableAmount.serializer().descriptor))
    }

    test("an element rename changes the hash") {
        StepSchemaHash.ofDescriptor("fetch", 1, Order.serializer().descriptor)
            .shouldNotBe(StepSchemaHash.ofDescriptor("fetch", 1, OrderWithRenamedId.serializer().descriptor))
    }

    test("a recursive type is cycle-safe, finite, and deterministic") {
        val first = StepSchemaHash.ofDescriptor("walk", 1, TreeNode.serializer().descriptor)
        val second = StepSchemaHash.ofDescriptor("walk", 1, TreeNode.serializer().descriptor)
        first shouldBe second
        first.shouldMatch("[0-9a-f]{64}")
    }
})
