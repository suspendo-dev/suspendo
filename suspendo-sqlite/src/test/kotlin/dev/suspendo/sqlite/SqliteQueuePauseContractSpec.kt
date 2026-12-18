package dev.suspendo.sqlite

import dev.suspendo.test.AbstractQueuePauseContract
import dev.suspendo.test.VirtualClock
import java.nio.file.Files
import java.time.Instant

/**
 * Verifies [SqliteJournal] against [AbstractQueuePauseContract] (issue #291) against a
 * **file-backed** store (a temp file, deleted on exit). [renewJournal] opens a fresh
 * journal over the same file — the restart shape the acceptance criteria name — so the
 * pause-survives-restart case runs on this backend.
 */
class SqliteQueuePauseContractSpec : AbstractQueuePauseContract(
    newJournal = { SqliteJournal(storeJdbcUrl, clock = clock) },
    advanceTime = { clock.advanceBy(it) },
    renewJournal = { SqliteJournal(storeJdbcUrl, clock = clock) },
) {
    companion object {
        private val clock = VirtualClock(Instant.parse("2026-12-19T10:00:00Z"))

        private val storeJdbcUrl: String by lazy {
            val dbFile = Files.createTempFile("suspendo-queue-pause-contract", ".db")
            dbFile.toFile().deleteOnExit()
            "jdbc:sqlite:${dbFile.toAbsolutePath()}"
        }
    }
}
