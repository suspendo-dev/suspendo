package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.RunListing
import io.ktor.server.application.ApplicationPlugin
import io.ktor.server.application.createApplicationPlugin

/**
 * Suspendo web console plugin (design notes D25, issue #297) — the embedded,
 * server-rendered operator console mounted inside the *host's own* Ktor
 * application under [ConsoleConfig.basePath]. One more opt-in install on the
 * application the engine already lives in: no orchestrator, no second server,
 * no SPA bundle — plain kotlinx.html answered by Ktor routes, every action a
 * `<form method="post">` answered by a 303 redirect (post/redirect/get), so
 * the console works with JavaScript disabled.
 *
 * **Auth posture — bring your own.** The console mounts plain routes into the
 * host's `Application`, so the host's existing authentication and
 * authorization middleware guards them exactly like its own routes; the
 * console ships no login, no user store, no token check. Guard the path with
 * middleware or network policy — console forms *mutate* journal state (kill,
 * prune, side-effect resolution, requeue), a louder version of the admin
 * routes' production warning. 0.x ships no CSRF-token machinery: the posture
 * relies on the host's cookie configuration (modern `SameSite=Lax` defaults
 * refuse cross-site form posts); hosts with stricter needs wrap the path.
 *
 * Capability-aware rendering throughout: a page whose journal capability is
 * missing is hidden from the navigation (where the admin routes answer 501 —
 * the page itself still answers its 501-equivalent notice when addressed
 * directly), so the console never shows a button it cannot back. The install
 * fail-fasts mirror the `admin { ... }` block: a journal must be configured,
 * and it must implement `dev.suspendo.core.RunListing` — the runs surface is
 * the one capability every console build serves.
 *
 * The plugin is deliberately independent of `install(Suspendo)`: it consumes
 * the journal directly, never the admin HTTP (the console is their sibling,
 * not their client), so hosts can run it beside any journal wiring.
 */
public val SuspendoConsole: ApplicationPlugin<ConsoleConfig> = createApplicationPlugin(
    name = "SuspendoConsole",
    createConfiguration = ::ConsoleConfig,
) {
    val config = pluginConfig

    require(config.pageSize > 0) { "Suspendo Console `pageSize` must be positive, got ${config.pageSize}" }
    require(config.basePath.isNotBlank()) { "Suspendo Console `basePath` must not be blank, got ${config.basePath}" }
    // The same require the engine's sideEffect { } makes on its maxKeyAge knob; finite because
    // the guardrail's age comparison and its rendering convert to java.time, which cannot carry
    // an infinite span.
    config.sideEffectMaxKeyAge?.let { maxKeyAge ->
        require(maxKeyAge.isFinite() && maxKeyAge.isPositive()) {
            "Suspendo Console `sideEffectMaxKeyAge` must be positive and finite, got $maxKeyAge"
        }
    }
    val journal: Journal = checkNotNull(config.journal) {
        "Suspendo Console requires a journal — set `journal = ...` inside install(SuspendoConsole) { ... }"
    }
    check(journal is RunListing) {
        "Suspendo Console requires a journal implementing dev.suspendo.core.RunListing " +
            "(${journal::class.qualifiedName} does not) — use a capable backend or remove the console"
    }

    application.suspendoConsoleRoutes(
        ConsoleContext(
            basePath = config.basePath,
            journal = journal,
            pageSize = config.pageSize,
            pages = defaultConsolePages,
            queueSpecs = config.queueSpecs,
            sideEffectMaxKeyAge = config.sideEffectMaxKeyAge,
            stepPeeks = config.stepPeeks,
            metricsPath = config.metricsPath,
        ),
    )
}
