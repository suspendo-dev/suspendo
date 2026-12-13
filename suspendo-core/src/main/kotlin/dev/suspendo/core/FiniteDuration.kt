package dev.suspendo.core

import java.time.Duration
import kotlin.time.Duration as KotlinDuration
import kotlin.time.toJavaDuration

/**
 * The conversion behind every `kotlin.time.Duration` twin of a public `java.time.Duration`
 * parameter (design notes, D23 part 1): the twin converts its duration here and delegates
 * to the original, unchanged. A finite value converts exactly — both types are
 * nanosecond-precise. A non-finite one ([KotlinDuration.INFINITE] or its negation) fails
 * fast with [IllegalArgumentException], naming [name]: the plain conversion does not fail
 * but saturates at `java.time`'s largest value, so a deadline would overflow far from the
 * call (`Instant.plus`) and a poll interval, a retention or a retry delay would be accepted
 * silently. The workflow-side reading of an infinite timeout ("no deadline", D11/D17) is
 * deliberately not extended to these caller-side bounds.
 */
@PublishedApi
internal fun KotlinDuration.toFiniteJavaDuration(name: String): Duration {
    require(isFinite()) { "$name must be finite, got $this" }
    return toJavaDuration()
}
