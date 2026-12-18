package dev.suspendo.test

import java.time.Instant

/**
 * Verifies [InMemoryJournal] against [AbstractQueuePauseContract] (issue #291).
 * No [renewJournal]: an in-memory store lives in its journal instance, so a
 * "restart" would be a fresh empty store — the restart case runs on the file-backed
 * SQLite and Postgres backends.
 */
class InMemoryQueuePauseContractSpec : AbstractQueuePauseContract(
    newJournal = { InMemoryJournal(clock) },
    advanceTime = { clock.advanceBy(it) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-19T10:00:00Z"))
    }
}
