package dev.suspendo.core

import dev.suspendo.test.AbstractTimerJournalContract
import dev.suspendo.test.InMemoryJournal

/**
 * The canonical timer journal contract ([AbstractTimerJournalContract] in
 * suspendo-test, design notes D4) against core's in-memory development backend.
 */
class TimerJournalProtocolSpec : AbstractTimerJournalContract({ InMemoryJournal() })
