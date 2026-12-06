package dev.suspendo.postgres

import dev.suspendo.core.QueueItemFailedException
import dev.suspendo.core.QueueItemStatus
import dev.suspendo.core.QueuePoller
import dev.suspendo.core.QueueSpec
import dev.suspendo.core.Suspendo
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Duration
import java.util.UUID

/**
 * Runs a scan loop on a separate journal connection while the test body awaits
 * (the cross-process shape: poller on "another worker", producer in the test).
 *
 * The poller's dispatcher is injected (issue #215); the multithreaded default
 * keeps the loop scanning while the body awaits — a constrained single-thread
 * dispatcher could stall the very enqueue the test waits on.
 */
private suspend fun <T> withLivePoller(
    spec: QueueSpec<*>,
    pollerDispatcher: CoroutineDispatcher = Dispatchers.Default,
    block: suspend () -> T,
): T = coroutineScope {
    val poller = QueuePoller(PostgresJournal(TestPostgres.dataSource), listOf(spec))
    val scanJob = launch(pollerDispatcher) {
        while (isActive) {
            runCatching { poller.pollOnce() } // a failing scan aborts itself; the loop keeps scanning
            delay(20)
        }
    }
    try {
        block()
    } finally {
        scanJob.cancel()
    }
}

/**
 * [Suspendo.enqueueAndAwait] end-to-end on real Postgres (design notes, D18; issue #108):
 * a producer-side wait resolves against a live [QueuePoller] on another connection —
 * the cross-process shape the API exists for — including dedup composition and the
 * DEAD dead-letter path.
 */
class PostgresEnqueueAndAwaitSpec : FunSpec({

    if (TestPostgres.available) {
        val journal = PostgresJournal(TestPostgres.dataSource)
        test("enqueueAndAwait resolves the decoded result step payload from a live Postgres poller") {
            val q = "pg-await-${UUID.randomUUID()}"
            val spec = QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                step("result") { "\"done:$payload\"" }
            }

            val result = withLivePoller(spec) {
                Suspendo.enqueueAndAwaitOrNull<String, String>(
                    journal, q, "task-1", timeout = Duration.ofSeconds(30),
                    resultStepName = "result",
                    pollInterval = Duration.ofMillis(20),
                )
            }

            result shouldBe "done:task-1"
            journal.listQueueItems(q).single().status shouldBe QueueItemStatus.COMPLETED
        }

        test("enqueueAndAwait deduplication composes across producers on real Postgres") {
            val q = "pg-await-dedup-${UUID.randomUUID()}"
            val spec = QueueSpec<String>(q, maxConcurrency = 1) { payload ->
                step("result") { "\"done:$payload\"" }
            }

            val (first, duplicate) = withLivePoller(spec) {
                val first = Suspendo.enqueueAndAwaitOrNull<String, String>(
                    journal, q, "task-1", timeout = Duration.ofSeconds(30),
                    deduplicationKey = "shared-1", resultStepName = "result",
                    pollInterval = Duration.ofMillis(20),
                )
                val duplicate = Suspendo.enqueueAndAwaitOrNull<String, String>(
                    journal, q, "task-1", timeout = Duration.ofSeconds(30),
                    deduplicationKey = "shared-1", resultStepName = "result",
                    pollInterval = Duration.ofMillis(20),
                )
                first to duplicate
            }

            first shouldBe "done:task-1"
            duplicate shouldBe "done:task-1"
            journal.listQueueItems(q).single().status shouldBe QueueItemStatus.COMPLETED
        }

        test("a consumer failing past its retry cap dead-letters and the await surfaces QueueItemFailedException") {
            val q = "pg-await-dead-${UUID.randomUUID()}"
            val spec = QueueSpec<String>(q, maxConcurrency = 1, maxFailures = 1, retryDelay = Duration.ZERO) {
                error("permanent boom")
            }

            val thrown = shouldThrow<QueueItemFailedException> {
                withLivePoller(spec) {
                    Suspendo.enqueueAndAwaitOrNull<String, Unit>(
                        journal, q, "doomed", timeout = Duration.ofSeconds(30),
                        pollInterval = Duration.ofMillis(20),
                    )
                }
            }

            thrown.status shouldBe QueueItemStatus.DEAD
            thrown.queueName shouldBe q
            journal.listQueueItems(q).single().status shouldBe QueueItemStatus.DEAD
        }
    }
})
