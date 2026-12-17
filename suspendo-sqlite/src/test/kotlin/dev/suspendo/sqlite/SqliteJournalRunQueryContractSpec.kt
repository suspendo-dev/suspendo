package dev.suspendo.sqlite

import dev.suspendo.test.AbstractRunQueryContract

/**
 * The read-only run-query capability contract (design notes, D24; issue #277)
 * against SQLite. Step rows are durable here, so the contract's
 * durable-step-row cases run too.
 */
class SqliteJournalRunQueryContractSpec : AbstractRunQueryContract<SqliteJournal>(
    newJournal = { SqliteJournal("jdbc:sqlite::memory:") },
    markTerminal = { journal, workflowId -> journal.markWorkflowCompleted(workflowId) },
    hasDurableStepRows = true,
)
