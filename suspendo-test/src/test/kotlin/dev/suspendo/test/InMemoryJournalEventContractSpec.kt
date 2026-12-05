package dev.suspendo.test

/**
 * Shared [AbstractEventJournalContract] (D21) against the testkit [InMemoryJournal];
 * the storage-level row-count seam reads the map whose key **is** the storage PK.
 */
class InMemoryJournalEventContractSpec : AbstractEventJournalContract(
    newJournal = { InMemoryJournal() },
    countEventRows = { journal, workflowId, eventName ->
        (journal as InMemoryJournal).storedEventRowCount(workflowId, eventName)
    },
)
