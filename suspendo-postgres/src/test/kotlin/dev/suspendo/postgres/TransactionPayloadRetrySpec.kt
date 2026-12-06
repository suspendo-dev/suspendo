package dev.suspendo.postgres

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.lang.reflect.Proxy
import java.sql.Connection
import java.sql.SQLException
import javax.sql.DataSource

/**
 * The payload-retry gate of [transactionWithPayload] (issues #173/#191),
 * unit-tested against stubbed JDBC: a data exception (SQLSTATE class 22 —
 * Postgres's verdict for "not storable as jsonb") runs the transaction **once
 * more** binding the lossless raw-payload wrapper, while any other SQLSTATE
 * propagates on the first failure with no retry. The stub rejects every
 * statement and records the payload each attempt bound via `setString`.
 */
class TransactionPayloadRetrySpec : FunSpec({

    test("a SQLSTATE-class-22 failure retries the transaction once, binding the wrapped payload") {
        val bound = mutableListOf<String?>()
        val dataSource = failingPayloadDataSource("22001", bound)

        shouldThrow<SQLException> {
            transactionWithPayload(dataSource, "not json") { connection, payload ->
                connection.prepareStatement("upsert").use { statement ->
                    statement.setString(1, payload)
                    statement.executeUpdate()
                }
            }
        }

        bound.size shouldBe 2 // the common attempt plus exactly one wrapper retry
        bound[0] shouldBe "not json"
        bound[1] shouldBe wrapRawPayload("not json")
    }

    test("a non-data SQLSTATE propagates on the first failure with no retry") {
        val bound = mutableListOf<String?>()
        val dataSource = failingPayloadDataSource("42601", bound)

        val failure = shouldThrow<SQLException> {
            transactionWithPayload(dataSource, "any") { connection, payload ->
                connection.prepareStatement("upsert").use { statement ->
                    statement.setString(1, payload)
                    statement.executeUpdate()
                }
            }
        }

        failure.sqlState shouldBe "42601"
        bound.size shouldBe 1
        bound.single() shouldBe "any"
    }

    test("a null payload retries with a null wrapper binding") {
        val bound = mutableListOf<String?>()
        val dataSource = failingPayloadDataSource("22P01", bound)

        shouldThrow<SQLException> {
            transactionWithPayload(dataSource, null) { connection, payload ->
                connection.prepareStatement("upsert").use { statement ->
                    statement.setString(1, payload)
                    statement.executeUpdate()
                }
            }
        }

        bound.size shouldBe 2
        bound[0] shouldBe null
        bound[1] shouldBe null
    }
})

/**
 * A [DataSource] whose connections reject every statement with a [SQLException]
 * carrying [sqlState]; `setString` records the bound payload into [bound] first.
 */
private fun failingPayloadDataSource(sqlState: String, bound: MutableList<String?>): DataSource {
    val statement = Proxy.newProxyInstance(
        TransactionPayloadRetrySpec::class.java.classLoader,
        arrayOf(java.sql.PreparedStatement::class.java),
        statementHandler(sqlState, bound),
    )
    val connection = Proxy.newProxyInstance(
        TransactionPayloadRetrySpec::class.java.classLoader,
        arrayOf(Connection::class.java),
        connectionHandler(statement, sqlState),
    )
    return Proxy.newProxyInstance(
        TransactionPayloadRetrySpec::class.java.classLoader,
        arrayOf(DataSource::class.java),
        dataSourceHandler(connection),
    ) as DataSource
}

/** Rejects every statement call, recording the payload a `setString` bound before raising. */
private fun statementHandler(sqlState: String, bound: MutableList<String?>) =
    java.lang.reflect.InvocationHandler { _, method, args ->
        if (method.name == "setString") bound.add(args?.getOrNull(1) as String?)
        throw SQLException("payload rejected", sqlState)
    }

/** Books the transaction (close/commit/rollback/auto-commit flips) and hands out the statement. */
private fun connectionHandler(statement: Any, sqlState: String) =
    java.lang.reflect.InvocationHandler { _, method, _ ->
        when (method.name) {
            "close", "commit", "rollback", "setAutoCommit", "clearWarnings" -> null
            "isClosed", "getAutoCommit" -> false
            "prepareStatement" -> statement
            else -> throw SQLException("payload rejected", sqlState)
        }
    }

/** Answers [connection]; no other DataSource method may be reached by the retry-gate tests. */
private fun dataSourceHandler(connection: Any) =
    java.lang.reflect.InvocationHandler { _, method, _ ->
        if (method.name == "getConnection") connection else throw UnsupportedOperationException(method.name)
    }
