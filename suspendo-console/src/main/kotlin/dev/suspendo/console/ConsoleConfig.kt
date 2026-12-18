package dev.suspendo.console

import dev.suspendo.core.Journal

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
}
