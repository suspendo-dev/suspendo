package dev.suspendo.core

import java.time.Instant

/**
 * Injectable time source for engine code (design notes D4/D5). Timers, retry
 * backoff and leases must never read wall time directly, or virtual-time
 * tests are impossible.
 *
 * Every component that reads time takes a [Clock] instead: production wiring
 * passes [Clock.system], tests pass a virtual implementation such as the
 * suspendo-test `VirtualClock`.
 */
public fun interface Clock {

    /** Current point in time. Implementations must be safe to call from any thread. */
    public fun now(): Instant

    public companion object {
        /** The real wall clock — the production wiring of [Clock]. */
        public val system: Clock = Clock { Instant.now() }
    }
}
