package dev.suspendo.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class SuspendoSpec : FunSpec({
    test("library version constant is present") {
        Suspendo.VERSION shouldBe "0.0.1-SNAPSHOT"
    }
})
