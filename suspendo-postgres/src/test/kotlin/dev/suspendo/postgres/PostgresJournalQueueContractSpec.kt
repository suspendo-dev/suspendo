package dev.suspendo.postgres

import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.test.AbstractQueueJournalContract
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared [AbstractQueueJournalContract] (D18) against real Postgres (Testcontainers)
 * plus multi-worker `maxConcurrency` gate and FIFO ordering under concurrency.
 */
class PostgresJournalQueueContractSpec : AbstractQueueJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
) {
    init {
        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("multi-worker claimNextItem enforces maxConcurrency and FIFO ordering on Postgres") {
                val q = "pg-concurrent-${UUID.randomUUID()}"
                val ids = (1..6).map { i -> Suspendo.enqueue(journal, q, i).itemId }

                val gate = CompletableDeferred<Unit>()
                val workers = List(4) { idx -> PostgresJournal(TestPostgres.dataSource) to "worker-$idx" }
                val firstWave = coroutineScope {
                    val calls = workers.map { (workerJournal, workerId) ->
                        async {
                            gate.await()
                            workerJournal.claimNextItem(q, maxConcurrency = 2, workerId = workerId, leaseDuration = Duration.ofSeconds(30))
                        }
                    }
                    gate.complete(Unit)
                    calls.awaitAll().filterNotNull()
                }

                // Exactly 2 slots granted despite 4 concurrent workers
                firstWave shouldHaveSize 2
                firstWave.map { it.itemId }.sortedBy { it.value } shouldBe ids.take(2)
            }

            test("end-to-end QueuePoller enforces maxConcurrency across concurrent workers on Postgres") {
                val q = "pg-e2e-${UUID.randomUUID()}"
                val inFlight = AtomicInteger(0)
                val peak = AtomicInteger(0)
                val processed = mutableListOf<Int>()

                repeat(4) { i -> Suspendo.enqueue(journal, q, i) }

                val spec = QueueSpec<Int>(q, maxConcurrency = 2) { value ->
                    val current = inFlight.incrementAndGet()
                    peak.updateAndGet { maxOf(it, current) }
                    try {
                        step("work") {
                            delay(25)
                            value.toString()
                        }
                        synchronized(processed) { processed.add(value) }
                    } finally {
                        inFlight.decrementAndGet()
                    }
                }

                coroutineScope {
                    val pollers = List(2) { idx ->
                        async {
                            QueuePoller(
                                journal = PostgresJournal(TestPostgres.dataSource),
                                queues = listOf(spec),
                                workerId = "pg-w-$idx",
                            ).pollOnce()
                        }
                    }
                    pollers.awaitAll()
                }

                peak.get() shouldBeLessThanOrEqual 2
                processed.sorted() shouldBe listOf(0, 1, 2, 3)
                journal.listQueueItems(q, QueueItemStatus.COMPLETED) shouldHaveSize 4
            }
        }
    }
}
