package dev.suspendo.postgres

import dev.suspendo.core.EnqueueResult
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import dev.suspendo.test.AbstractQueueJournalContract
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Shared [AbstractQueueJournalContract] (D18) against real Postgres (Testcontainers)
 * plus multi-worker `maxConcurrency` gate, FIFO ordering under concurrency, and the
 * D22 bounded-depth boundary under racing enqueues.
 *
 * The journal judges queue retry delays and lease expiries with Postgres `now()`
 * (issue #186), so `advanceTime` ages the queue rows on the database side instead
 * of sleeping — the clock-window tests stay deterministic on slow runners.
 */
class PostgresJournalQueueContractSpec : AbstractQueueJournalContract(
    newJournal = { if (TestPostgres.available) PostgresJournal(TestPostgres.dataSource) else null },
    advanceTime = { TestPostgres.ageQueueClocks(it) },
) {
    init {
        if (TestPostgres.available) {
            val journal = PostgresJournal(TestPostgres.dataSource)

            test("multi-worker claimNextItem enforces maxConcurrency and FIFO ordering on Postgres") {
                val q = "pg-concurrent-${UUID.randomUUID()}"
                val ids = (1..6).map { i ->
                    Suspendo.enqueue(journal, q, i).shouldBeInstanceOf<EnqueueResult.Accepted>().itemId
                }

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

            test("racing enqueues at the maxDepth boundary never overshoot (advisory-lock atomicity, issue #167)") {
                val q = "pg-depth-race-${UUID.randomUUID()}"
                // two PENDING items already sit at the boundary of maxDepth 3: exactly
                // ONE of the 8 racing enqueues may win the single remaining slot
                repeat(2) { n -> Suspendo.enqueue(journal, q, n) }

                val maxDepth = 3L
                val racers = 8
                val startGate = CountDownLatch(1)
                val pool = Executors.newFixedThreadPool(racers)
                try {
                    val futures = (1..racers).map { racer ->
                        CompletableFuture.supplyAsync({
                            startGate.await()
                            runBlocking {
                                PostgresJournal(TestPostgres.dataSource).enqueue(q, """{"racer":$racer}""", maxDepth = maxDepth)
                            }
                        }, pool)
                    }
                    startGate.countDown()
                    val results = futures.map { it.get(30, TimeUnit.SECONDS) }

                    val accepted = results.filterIsInstance<EnqueueResult.Accepted>()
                    val refused = results.filterIsInstance<EnqueueResult.Refused>()
                    accepted shouldHaveSize 1
                    refused shouldHaveSize racers - 1
                    // every refusal reports the honest boundary count read under the lock
                    refused.forEach { result ->
                        result.queueName shouldBe q
                        result.maxDepth shouldBe maxDepth
                        result.currentDepth shouldBe maxDepth
                    }
                    journal.queueDepth(q) shouldBe maxDepth
                } finally {
                    pool.shutdownNow()
                }
            }
        }
    }
}
