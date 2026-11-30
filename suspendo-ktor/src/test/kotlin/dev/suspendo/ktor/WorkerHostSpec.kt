package dev.suspendo.ktor

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class WorkerHostSpec : FunSpec({

    test("start launches the configured number of active workers") {
        val host = PollingWorkerHost(workerCount = 3, poll = { false })

        host.start()

        val jobs = host.workerJobs()
        jobs.size shouldBe 3
        jobs.all { it.isActive } shouldBe true
        host.close()
    }

    test("starting twice is rejected") {
        val host = PollingWorkerHost(workerCount = 1, poll = { false })
        host.start()

        shouldThrow<IllegalStateException> { host.start() }
        host.close()
    }

    test("drain waits for in-flight work and accepts no new work afterwards") {
        var polls = 0
        val inFlightStarted = CompletableDeferred<Unit>()
        val inFlightFinish = CompletableDeferred<Unit>()
        val host = PollingWorkerHost(workerCount = 1, poll = {
            polls++
            if (polls == 1) {
                // simulate a long in-flight step
                inFlightStarted.complete(Unit)
                inFlightFinish.await()
                true
            } else {
                false
            }
        })
        host.start()
        inFlightStarted.await()

        coroutineScope {
            val drain = async { host.drain(5.seconds) }
            withTimeout(5.seconds) { while (!host.isDraining()) delay(5) }
            // draining began while the step is still in flight
            host.workerJobs().single().isActive shouldBe true
            inFlightFinish.complete(Unit)
            drain.await() shouldBe DrainResult.Drained
        }

        polls shouldBe 1 // no new work pulled after draining began
        host.workerJobs().single().isCompleted shouldBe true
        host.close()
    }

    test("drain is bounded by the timeout; close releases the rest") {
        val pollEntered = CompletableDeferred<Unit>()
        val neverFinish = CompletableDeferred<Unit>()
        val host = PollingWorkerHost(workerCount = 1, poll = {
            pollEntered.complete(Unit)
            neverFinish.await()
            true
        })
        host.start()
        pollEntered.await()

        host.drain(50.milliseconds) shouldBe DrainResult.TimedOut
        val job = host.workerJobs().single()
        job.isActive shouldBe true // in-flight work still held

        host.close()
        job.join()
        job.isActive shouldBe false
    }

    test("drain without start is a no-op success") {
        val host = PollingWorkerHost(workerCount = 1, poll = { true })

        host.drain(1.seconds) shouldBe DrainResult.Drained
        host.close()
    }

    test("close is idempotent and safe after drain") {
        val host = PollingWorkerHost(workerCount = 1, poll = { false })
        host.start()

        host.drain(1.seconds) shouldBe DrainResult.Drained
        host.close()
        host.close() // must not throw
    }

    test("a failing poll kills only its own worker") {
        val errors = CopyOnWriteArrayList<Throwable>()
        val failingPollEntered = CompletableDeferred<Unit>()
        val firstPoll = AtomicBoolean(true)
        val host = PollingWorkerHost(
            workerCount = 2,
            poll = {
                if (firstPoll.compareAndSet(true, false)) {
                    failingPollEntered.complete(Unit)
                    error("poll failed")
                }
                false
            },
            onWorkerError = { errors += it },
        )
        host.start()
        failingPollEntered.await()
        withTimeout(5.seconds) { while (errors.isEmpty()) delay(5) }

        errors.single().message shouldBe "poll failed"
        // the sibling keeps polling; the dead worker does not hang the drain
        host.workerJobs().count { it.isActive } shouldBe 1
        host.drain(5.seconds) shouldBe DrainResult.Drained
        host.close()
    }
})
