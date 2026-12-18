package dev.suspendo.console

import dev.suspendo.core.Journal
import dev.suspendo.core.QueueSpec

/**
 * Configuration of the [SuspendoConsole] plugin:
 *
 * ```
 * install(SuspendoConsole) {
 *     journal = PostgresJournal(dataSource)
 *     basePath = "/console"
 *     pageSize = 50
 * }
 * ```
 */
public class ConsoleConfig {

    /**
     * The journal the console pages read and write — the same capability casts
     * the admin routes perform: `RunListing` required (install fails fast
     * without it), every other capability optional (see [ConsolePage]).
     * Required — installing the plugin without one fails fast.
     */
    public var journal: Journal? = null

    /**
     * Path prefix the console mounts under. Defaults to `/console`.
     */
    public var basePath: String = "/console"

    /**
     * Runs per page on the console's listing pages. Defaults to 50; the pages
     * cap at 500 (the queue-items route's limits, design notes D25).
     */
    public var pageSize: Int = 50

    /**
     * The host's registered queue specs — the Queues page's spec domain (design
     * notes D25 slice 4). The console is deliberately independent of
     * `install(Suspendo)`, so the host declares here the same [QueueSpec]s it
     * registered on the queue poller — this list is the console's
     * `SuspendoQueueSpecs`-equivalent, the domain the admin `GET {basePath}/queues`
     * summary is built from. One summary row renders per declared spec; an
     * empty list renders the empty state.
     */
    public val queueSpecs: MutableList<QueueSpec<*>> = mutableListOf()

    /**
     * The host's metrics endpoint path — where the host exposes its metrics
     * facade (e.g. `/actuator/metrics` on a Boot app, the scrape path of a
     * Prometheus registry) — or `null` (the default) when the host links none.
     *
     * The console never *reads* meters: the event-time counters (design notes
     * D25 — `suspendo.sideeffects.unknown`, `suspendo.step.schema.mismatch`,
     * `suspendo.step.duration`) live in the host's metrics system, which the
     * console module does not depend on, so the metrics panel **links** them
     * (issue #303) instead of faking numbers it cannot reconstruct from the
     * journal. When this is set, each counter renders as a link to
     * `<metricsPath>/<meter-name>` (the Micrometer metrics-endpoint
     * convention); when `null`, the counters render as plain names with a note
     * pointing at this knob.
     */
    public var metricsPath: String? = null
}
