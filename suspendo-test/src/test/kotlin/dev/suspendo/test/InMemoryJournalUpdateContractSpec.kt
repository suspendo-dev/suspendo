package dev.suspendo.test

import dev.suspendo.core.WorkflowId

/** Runs [AbstractUpdateJournalContract] (D19) against the testkit's [InMemoryJournal]. */
class InMemoryJournalUpdateContractSpec : AbstractUpdateJournalContract(
    newJournal = { InMemoryJournal() },
    markTerminal = { journal, workflowId, completed ->
        val mem = journal as InMemoryJournal
        if (completed) mem.markWorkflowCompleted(workflowId) else mem.markWorkflowFailed(workflowId)
    },
)
