# suspendo-micrometer

Micrometer bindings for Suspendo (`io.github.suspendo-dev:suspendo-micrometer`).

## Usage

```kotlin
SuspendoMetrics.journalStatusCounts(journal, meterRegistry)
SuspendoMetrics.unknownSideEffects(journal, meterRegistry)
SuspendoMetrics.queueGauges(journal, queues, meterRegistry)
SuspendoMetrics.retentionMetrics(journal, retention, meterRegistry)
SuspendoJournalMetrics(journal, Tags.of("journal", "orders")).bindTo(meterRegistry)
```

All bindings are pull-based: gauges read the journal on every scrape, bridging
the suspend journal API with a short blocking await on the metrics-scanner
thread.

## Journal status gauges

`SuspendoMetrics.journalStatusCounts(journal, registry)` registers one gauge
per `StepStatus` under the name `suspendo.journal.steps` with a `status` tag
(`RUNNING` / `COMPLETED` / `FAILED`), polled from the journal on every scrape.

The journal must implement the optional `dev.suspendo.core.StepStatusCounts`
capability: `PostgresJournal` counts real table rows, the suspendo-test
`InMemoryJournal` mirrors its recorded outcomes (it never reports `RUNNING` —
nothing durable is recorded in-memory). A journal without the capability makes
`journalStatusCounts` fail fast instead of registering gauges that would
silently report zeros.

## Unknown side effects

`SuspendoMetrics.unknownSideEffects(journal, registry)` registers the gauge
`suspendo.sideeffects.unknown`: the count of persisted side-effect rows
currently in `INTENT_RECORDED` state (design notes D12) — write-ahead intents
whose outcome is unknown after a crash and that an operator or reconciler must
resolve. The journal must implement the `SideEffectResolutionOps` capability,
or the binding fails fast.

## Queue gauges

`SuspendoMetrics.queueGauges(journal, queues, registry)` registers a pair of
gauges per host-declared `QueueSpec`: `suspendo.queue.depth` (PENDING items —
the value `QueueJournal.queueDepth` returns) and `suspendo.queue.dead`
(terminal DEAD dead-letter items), both tagged by queue name. The tag domain
is the registered specs — never a `SELECT DISTINCT queue_name` over the
journal — so meter cardinality stays bounded, and queues without items report
`0.0`. The journal must implement the `QueueJournal` capability, or the
binding fails fast.

## Retention metrics

`SuspendoMetrics.retentionMetrics(journal, retention, registry)` binds the
retention pair (design notes D20): the gauge `suspendo.retention.prunable`
polls `RetentionOps.countPrunable` for the configured cutoff on every scrape
(the operational dry run behind the scheduled prune), and the counter
`suspendo.retention.pruned` is incremented per completed prune batch — the
host's prune loop calls `SuspendoRetentionMetrics.incrementPruned(result)`
with the returned `PruneResult`. The counter carries one series per journal
table under the `table` tag (`runs`, `steps`, `timers`, `signals`,
`signal_waits`, `side_effects`, `queue_items`, `events`), all created at bind
time at zero. The journal must implement the `RetentionOps` capability, or the
binding fails fast.
