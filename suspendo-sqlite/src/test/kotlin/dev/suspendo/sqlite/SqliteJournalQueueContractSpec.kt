package dev.suspendo.sqlite

import dev.suspendo.test.AbstractQueueJournalContract
import dev.suspendo.test.VirtualClock
import java.time.Instant

/** Verifies [SqliteJournal] against [AbstractQueueJournalContract] (D18). */
class SqliteJournalQueueContractSpec : AbstractQueueJournalContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:", clock = clock) },
    advanceTime = { clock.advanceBy(it) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-03T10:00:00Z"))
    }
}
