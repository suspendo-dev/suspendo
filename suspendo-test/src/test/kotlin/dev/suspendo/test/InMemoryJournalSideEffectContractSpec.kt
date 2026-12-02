package dev.suspendo.test

/**
 * The testkit's in-memory journal against the canonical side-effect contract (D12/D13).
 */
class InMemoryJournalSideEffectContractSpec : AbstractSideEffectJournalContract({ InMemoryJournal() })
