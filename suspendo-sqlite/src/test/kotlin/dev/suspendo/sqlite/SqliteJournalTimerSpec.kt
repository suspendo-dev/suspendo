package dev.suspendo.sqlite

import dev.suspendo.test.AbstractTimerJournalContract

/**
 * The shared timer protocol contract ([AbstractTimerJournalContract] in
 * suspendo-test, design notes D4) against an in-memory SQLite database.
 */
class SqliteJournalTimerSpec : AbstractTimerJournalContract({ SqliteJournal("jdbc:sqlite::memory:") })
