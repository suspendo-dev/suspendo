package dev.suspendo.core

/**
 * The engine's logger (design notes, D10 v2): a single `dev.suspendo.core`
 * [System.Logger] — JEP 264, so the core module stays dependency-free while
 * hosts route the messages wherever their logging stack lives (JUL by
 * default; an SLF4J provider on the classpath takes over automatically).
 * Today only the D10 v2 schema-mismatch warnings go through it.
 */
internal object EngineLog {

    private val logger: System.Logger = System.getLogger("dev.suspendo.core")

    /** Emits one structured warning — always at [System.Logger.Level.WARNING]. */
    fun warn(message: String) {
        logger.log(System.Logger.Level.WARNING, message)
    }
}
