package dev.suspendo.sqlite

import dev.suspendo.test.AbstractJournalContract

/**
 * The shared journal protocol contract (design notes D3/D4) against an
 * in-memory SQLite database. Every case — including the timer cases — runs on
 * one journal instance backed by one connection (a `:memory:` database lives
 * exactly as long as its connection).
 */
class SqliteJournalContractSpec : AbstractJournalContract({ SqliteJournal("jdbc:sqlite::memory:") })
