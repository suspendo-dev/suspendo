package dev.suspendo.sqlite

import dev.suspendo.core.WorkflowId
import dev.suspendo.test.AbstractUpdateJournalContract

/**
 * Shared [AbstractUpdateJournalContract] (D19) against SQLite, plus SQLite-specific
 * assertions in [SqliteUpdateRepliesMigrationSpec] for the in-place pre-V7 upgrade.
 */
class SqliteJournalUpdateContractSpec : AbstractUpdateJournalContract(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:") },
    markTerminal = { journal, workflowId, completed ->
        val sqlite = journal as SqliteJournal
        if (completed) sqlite.markWorkflowCompleted(workflowId) else sqlite.markWorkflowFailed(workflowId)
    },
)
