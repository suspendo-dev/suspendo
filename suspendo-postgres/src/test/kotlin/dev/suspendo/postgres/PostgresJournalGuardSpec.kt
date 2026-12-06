package dev.suspendo.postgres

import dev.suspendo.core.StepRef
import dev.suspendo.core.WorkflowId
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource
import kotlin.time.Duration.Companion.seconds

/**
 * Pure-JVM tests for the fail-fast guards of [PostgresJournal] (D5): a zero
 * lease duration must throw [IllegalArgumentException] at construction and at
 * the two lease-taking calls **before** any connection opens — the stub
 * [DataSource] opens nothing, so a guard that failed to fire would surface as
 * the stub's own error instead of the expected exception.
 */
class PostgresJournalGuardSpec : FunSpec({

    val dataSource = UnreachableDataSource()

    test("a journal with a zero leaseDuration fails fast at construction") {
        shouldThrow<IllegalArgumentException> {
            PostgresJournal(dataSource, WorkerId("guard"), leaseDuration = 0.seconds)
        }
    }

    test("claimNext refuses a zero lease duration before touching the pool") {
        val journal = PostgresJournal(dataSource)
        val error = shouldThrow<IllegalArgumentException> {
            runBlocking { journal.claimNext(duration = 0.seconds) }
        }
        error.message shouldBe "lease duration must be at least 1ms, got 0s"
    }

    test("renewLease refuses a zero lease duration before touching the pool") {
        val journal = PostgresJournal(dataSource)
        val error = shouldThrow<IllegalArgumentException> {
            runBlocking { journal.renewLease(StepRef(WorkflowId("wf-guard"), "step"), duration = 0.seconds) }
        }
        error.message shouldBe "lease duration must be at least 1ms, got 0s"
    }
})

/** A DataSource that must never be reached: every guard above fires before any connection opens. */
private class UnreachableDataSource : DataSource {
    override fun getConnection(): Connection = error("no connection should be opened by a guard test")
    override fun getConnection(username: String?, password: String?): Connection =
        error("no connection should be opened by a guard test")

    override fun getLogWriter() = null
    override fun setLogWriter(out: java.io.PrintWriter?) = Unit
    override fun setLoginTimeout(seconds: Int) = Unit
    override fun getLoginTimeout() = 0
    override fun getParentLogger(): java.util.logging.Logger = java.util.logging.Logger.getLogger("suspendo-guard-test")
    override fun <T> unwrap(iface: Class<T>): T = throw SQLException("not a wrapper")
    override fun isWrapperFor(iface: Class<*>?) = false
}
