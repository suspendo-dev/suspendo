package dev.suspendo.test

import dev.suspendo.core.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration

/**
 * Mutable [Clock] for tests. Starts at a deterministic instant and only moves
 * when the test moves it — engine code (retry backoff, timer pollers, leases;
 * issues #3/#4) reads [now] and never notices that hours passed without a
 * real sleep.
 *
 * [VirtualClock] is a plain time source: advancing it does not wake parked
 * coroutines. `runWorkflow` provides the virtual-time coroutine scheduler,
 * so `delay()` inside steps never sleeps for real either.
 */
public class VirtualClock(startAt: Instant = Instant.ofEpochSecond(0)) : Clock {

    private val current = AtomicReference(startAt)

    /** The current virtual instant. */
    public override fun now(): Instant = current.get()

    /** Moves the virtual clock forward by [duration]. Moving backwards throws. */
    public fun advanceBy(duration: Duration) {
        advanceTo(now().plus(duration))
    }

    /**
     * [advanceBy] with [duration] in `kotlin.time.Duration` (design notes, D23): converts
     * and delegates to the `java.time` original above; a non-finite [duration]
     * ([KotlinDuration.INFINITE] or its negation) fails fast with [IllegalArgumentException].
     */
    public fun advanceBy(duration: KotlinDuration) {
        advanceBy(duration.toFiniteJavaDuration("duration"))
    }

    /** Moves the virtual clock to [instant]. Moving backwards throws. */
    public fun advanceTo(instant: Instant) {
        require(instant >= current.get()) {
            "virtual clock cannot move backwards: $instant is before ${current.get()}"
        }
        current.set(instant)
    }
}

private fun KotlinDuration.toFiniteJavaDuration(name: String): Duration {
    require(isFinite()) { "$name must be finite, got $this" }
    return toJavaDuration()
}
