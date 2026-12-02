package dev.suspendo.test

/** Runs [AbstractSignalJournalContract] (D13/D17) against the testkit's [InMemoryJournal]. */
class InMemoryJournalSignalContractSpec : AbstractSignalJournalContract(
    newJournal = { InMemoryJournal() },
    markTerminal = { journal, workflowId, completed ->
        val mem = journal as InMemoryJournal
        if (completed) mem.markWorkflowCompleted(workflowId) else mem.markWorkflowFailed(workflowId)
    },
)
