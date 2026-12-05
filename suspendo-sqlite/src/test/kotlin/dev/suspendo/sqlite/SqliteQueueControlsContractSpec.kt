package dev.suspendo.sqlite

import dev.suspendo.test.AbstractQueueControlsContract
import dev.suspendo.test.VirtualClock
import java.time.Instant

/** Verifies [SqliteJournal] against [AbstractQueueControlsContract] (D22) on the injected clock. */
class SqliteQueueControlsContractSpec : AbstractQueueControlsContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock) },
    advanceTime = { clock.advanceBy(it) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-05T10:00:00Z"))
    }
}
