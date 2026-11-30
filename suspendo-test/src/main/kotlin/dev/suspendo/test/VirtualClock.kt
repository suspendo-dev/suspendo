package dev.suspendo.test

import dev.suspendo.core.Clock
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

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

    /** Moves the virtual clock to [instant]. Moving backwards throws. */
    public fun advanceTo(instant: Instant) {
        require(instant >= current.get()) {
            "virtual clock cannot move backwards: $instant is before ${current.get()}"
        }
        current.set(instant)
    }
}
