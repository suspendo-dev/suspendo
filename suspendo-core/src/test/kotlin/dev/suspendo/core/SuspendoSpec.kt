package dev.suspendo.core

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.io.IOException

class SuspendoSpec : FunSpec({
    test("Suspendo.VERSION reads the pinned version resource") {
        // The test resource (src/test/resources/dev/suspendo/version.properties)
        // shadows the generated main resource on the test classpath, so the
        // assertion exercises the reader in every environment — not only
        // after processResources (#209). The jar packaging itself (generated
        // resource carrying the built version) is pinned by the unzip check
        // in the PR.
        Suspendo.VERSION shouldBe "0.0.0-test-pinned"
    }

    test("a classloader that cannot see the version resource yields \"unknown\"") {
        // Parentless loader: nothing but the bootstrap classloader to
        // delegate to, which cannot see the application resource.
        val isolated: ClassLoader = object : ClassLoader(null) {}
        Suspendo.versionFrom(isolated) shouldBe "unknown"

        // No classloader at all (e.g. the bootstrap loader itself).
        Suspendo.versionFrom(null) shouldBe "unknown"
    }

    test("an unreadable version resource yields \"unknown\" instead of throwing") {
        class Unreadable : ClassLoader(null) {
            override fun getResourceAsStream(name: String?): java.io.InputStream =
                throw IOException("unreadable")
        }
        Suspendo.versionFrom(Unreadable()) shouldBe "unknown"
    }
})
