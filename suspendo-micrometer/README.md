# suspendo-micrometer

Micrometer bindings for Suspendo (`io.github.suspendo-dev:suspendo-micrometer`).

## Usage

```kotlin
SuspendoMetrics.journalStatusCounts(journal, meterRegistry)
SuspendoJournalMetrics(journal, Tags.of("journal", "orders")).bindTo(meterRegistry)
```

Registers one gauge per `StepStatus` under the name `suspendo.journal.steps`
with a `status` tag (`RUNNING` / `COMPLETED` / `FAILED`), polled from the
journal on every scrape.

The journal must implement the optional `dev.suspendo.core.StepStatusCounts`
capability: `PostgresJournal` counts real table rows, the suspendo-test
`InMemoryJournal` mirrors its recorded outcomes (it never reports `RUNNING` —
nothing durable is recorded in-memory). A journal without the capability makes
`journalStatusCounts` fail fast instead of registering gauges that would
silently report zeros.
