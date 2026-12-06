package dev.suspendo.bench

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import dev.suspendo.core.Journal
import dev.suspendo.core.StepOutcome
import dev.suspendo.core.StepRef
import dev.suspendo.core.TimerRecord
import dev.suspendo.core.TimerRef
import dev.suspendo.core.TimerStatus
import dev.suspendo.core.WorkflowId
import dev.suspendo.postgres.PostgresJournal
import dev.suspendo.sqlite.SqliteJournal
import dev.suspendo.test.InMemoryJournal
import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import org.openjdk.jmh.annotations.Warmup
import org.openjdk.jmh.infra.Blackhole
import org.testcontainers.containers.PostgreSQLContainer
import org.testcontainers.utility.DockerImageName
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking

/**
 * Journal handle shared by the benchmark states: the journal under test plus
 * the backend resources that need teardown after the trial — the pooled
 * datasource and the Testcontainers container for `postgres`, the journal's
 * connection for `sqlite`, nothing for `inmemory`.
 */
internal class BenchJournal private constructor(
    /** The journal backend under test; every benchmark talks to it via the [Journal] protocol only. */
    val journal: Journal,
    private val resources: List<AutoCloseable>,
) : AutoCloseable {

    /** Best-effort teardown in reverse construction order; a failed close never masks the results. */
    override fun close() {
        for (resource in resources.asReversed()) {
            try {
                resource.close()
            } catch (ignored: Exception) {
                // teardown of a benchmark backend is best-effort by design
            }
        }
    }

    companion object {

        /** Builds the backend named by [backend]: `inmemory`, `sqlite`, `postgres`. */
        fun create(backend: String): BenchJournal = when (backend) {
            "inmemory" -> BenchJournal(InMemoryJournal(), emptyList())
            "sqlite" -> sqlite()
            "postgres" -> postgres()
            else -> throw IllegalArgumentException("unknown backend: $backend")
        }

        /** File-backed SQLite journal in a fresh temp directory — one database per trial (per fork). */
        private fun sqlite(): BenchJournal {
            val directory = Files.createTempDirectory("suspendo-bench-sqlite-")
            val url = "jdbc:sqlite:" + directory.resolve("journal.db").toAbsolutePath().toString().replace('\\', '/')
            val journal = SqliteJournal(url)
            return BenchJournal(journal, listOf(journal))
        }

        /**
         * Testcontainers Postgres — one container per trial (per fork JVM): trial isolation without
         * shared state, at the cost of a container start per trial (documented in the README). The
         * datasource is pooled the way a host app would wire it, and the journal DDL ships in the
         * suspendo-postgres jar, so `withInitScript` applies the real schema.
         */
        private fun postgres(): BenchJournal {
            val container = PostgreSQLContainer<Nothing>(DockerImageName.parse("postgres:18-alpine")).apply {
                withDatabaseName("suspendo")
                withUsername("suspendo")
                withPassword("suspendo")
                withInitScript("db/V1__create_step_journal.sql")
            }
            container.start()
            val pool = HikariDataSource(
                HikariConfig().apply {
                    jdbcUrl = container.jdbcUrl
                    username = container.username
                    password = container.password
                    maximumPoolSize = 8
                    poolName = "suspendo-bench"
                },
            )
            return BenchJournal(PostgresJournal(pool), listOf(pool, AutoCloseable { container.stop() }))
        }
    }
}

/**
 * Per-step write benchmarks (issue #38 scenarios a, b): [completeStep] journals one full step
 * completion (`markRunning` + `complete`, the two writes a real completed step does), and
 * [scheduleTimer] schedules one durable timer.
 *
 * The workload cycles over a bounded pool of [KEY_POOL_SIZE] refs instead of minting a fresh ref
 * per invocation: the in-memory baseline retains every record, and an ever-growing journal
 * collapses under GC mid-trial (measured: 2.5M ops/s warmup decaying to 50K ops/s by iteration 3).
 * The pool size is chosen so the two speeds get honest — but different — numbers, stated per
 * backend in the docs: at database-backend speeds a trial performs far fewer than [KEY_POOL_SIZE]
 * ops, so every measured op lands on a fresh ref (the first-completion write cost a real workflow
 * pays); the in-memory baseline burns through its pool during the first warmup iteration and
 * measures the steady-state terminal-record guard instead (a completed outcome is never
 * overwritten — the ceiling shape of the protocol). The committed suite runs every backend x
 * parameter with 3 forks x (3 warmup + 3 measurement) x 5s.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 3, time = 5)
@Fork(3)
open class StepWriteBench {

    /** Journal backend under test: `inmemory` baseline, `sqlite` file-backed, `postgres` Testcontainers. */
    @JvmField
    @Param("inmemory", "sqlite", "postgres")
    var backend: String = "inmemory"

    /** Serialized result payload size in characters (the pad inside the JSON payload, issue #38 param). */
    @JvmField
    @Param("64", "1024")
    var payloadSize: String = "64"

    private lateinit var harness: BenchJournal

    private lateinit var keyPool: Array<String>

    private val sequence = AtomicLong()

    private lateinit var payload: String

    /** Brings the backend up before the trial: journal, ref pool, JSON payload template. */
    @Setup(Level.Trial)
    fun setUp() {
        harness = BenchJournal.create(backend)
        keyPool = Array(KEY_POOL_SIZE) { index -> "w-$index" }
        // PostgresJournal stores payloads as jsonb (D7) — the benchmark payload is valid JSON so
        // every backend carries the same serialized result.
        payload = """{"pad":"${"x".repeat(payloadSize.toInt())}"}"""
    }

    /** Tears the backend down after the trial (container, pool, connection). */
    @TearDown(Level.Trial)
    fun tearDown() {
        harness.close()
    }

    /** Journals one full step completion, cycling over the bounded ref pool. */
    @Benchmark
    fun completeStep(blackhole: Blackhole) {
        val ref = StepRef(WorkflowId(nextKey()), "step")
        runBlocking {
            harness.journal.markRunning(ref)
            harness.journal.complete(ref, StepOutcome.Completed(payload))
        }
        blackhole.consume(ref)
    }

    /** Schedules one durable timer, cycling over the bounded ref pool; due 50ms out — nothing sleeps. */
    @Benchmark
    fun scheduleTimer(blackhole: Blackhole) {
        val ref = TimerRef(WorkflowId(nextKey()), "timer")
        val record = TimerRecord(ref, Instant.now().plusMillis(50), TimerStatus.SCHEDULED)
        runBlocking { harness.journal.scheduleTimer(record) }
        blackhole.consume(ref)
    }

    private fun nextKey(): String = keyPool[(sequence.incrementAndGet() % KEY_POOL_SIZE).toInt()]
}

/**
 * Timer-scan benchmark (issue #38 scenario c): one [Journal.pollDueTimers] scan over a journal
 * pre-seeded with [dueTimers] `SCHEDULED` timers already due. The scan never mutates (at-least-once
 * delivery by contract), so every invocation re-scans the same seeded set — the cost measured is
 * the indexed scan itself, not re-seeding.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.Throughput)
@OutputTimeUnit(TimeUnit.SECONDS)
@Warmup(iterations = 3, time = 5)
@Measurement(iterations = 3, time = 5)
@Fork(3)
open class PollScanBench {

    /** Journal backend under test: `inmemory` baseline, `sqlite` file-backed, `postgres` Testcontainers. */
    @JvmField
    @Param("inmemory", "sqlite", "postgres")
    var backend: String = "inmemory"

    /** Number of due `SCHEDULED` timers pre-seeded before the trial (the K of issue #38). */
    @JvmField
    @Param("10", "1000")
    var dueTimers: String = "10"

    private lateinit var harness: BenchJournal

    /** Brings the backend up and pre-seeds [dueTimers] due timers before the trial (no sleeps anywhere). */
    @Setup(Level.Trial)
    fun setUp() {
        harness = BenchJournal.create(backend)
        // Already-due by both clocks that gate delivery (the scan's instant and Postgres now() for
        // the postgres backend): seeded one second in the past.
        val seededAt = Instant.now().minusMillis(1000)
        runBlocking {
            repeat(dueTimers.toInt()) { index ->
                harness.journal.scheduleTimer(
                    TimerRecord(TimerRef(WorkflowId("seed-$index"), "timer"), seededAt, TimerStatus.SCHEDULED),
                )
            }
        }
    }

    /** Tears the backend down after the trial (container, pool, connection). */
    @TearDown(Level.Trial)
    fun tearDown() {
        harness.close()
    }

    /** One pollDueTimers scan over the seeded due timers. */
    @Benchmark
    fun pollScan(blackhole: Blackhole) {
        blackhole.consume(runBlocking { harness.journal.pollDueTimers(Instant.now()) })
    }
}

/** Size of the cycling ref pool for the write benchmarks (see [StepWriteBench]). */
private const val KEY_POOL_SIZE: Int = 1_000_000
