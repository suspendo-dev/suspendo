package dev.suspendo.core

import dev.suspendo.test.AbstractJournalContract
import dev.suspendo.test.InMemoryJournal

/**
 * The canonical journal contract ([AbstractJournalContract] in suspendo-test)
 * against the in-memory development backend. Storage backends run the same
 * cases — see the shared contract spec in suspendo-test.
 */
class JournalProtocolSpec : AbstractJournalContract({ InMemoryJournal() })
