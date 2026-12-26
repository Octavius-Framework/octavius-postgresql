package io.github.octaviusframework.driver.jdbc

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.exception.StatementExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import java.sql.Connection
import java.sql.DriverManager
import java.sql.Savepoint
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * How the JDBC surface fails: what it implements in an `OctaviusSQLException`, which a pool and a script runner read
 * as a `SQLException`, and what it does not implement as the driver's own exception.
 */
class JdbcFacadeFailureTest : AbstractIntegrationTest() {

    private fun <T> withConnection(block: (Connection) -> T): T =
        DriverManager.getConnection(TestDatabase.URL, TestDatabase.USER, TestDatabase.PASSWORD).use(block)

    @Test
    fun `a failed statement arrives as an OctaviusSQLException over the driver's exception, and the connection goes on`() {
        withConnection { connection ->
            val statement = connection.createStatement()

            val rejected = assertFailsWith<OctaviusSQLException> { statement.execute("SELEC 1") }
            assertEquals(StatementExceptionReason.SYNTAX_ERROR, assertIs<StatementException>(rejected.wrappedException).reason)
            assertEquals("42601", rejected.sqlState)

            val update = assertFailsWith<OctaviusSQLException> { statement.executeUpdate("UPDATE no_such_table SET x = 1") }
            assertEquals("42P01", update.sqlState)

            assertWraps(InvalidOperationExceptionReason.UNEXPECTED_RESULT) { statement.executeUpdate("SELECT 1") }
            assertEquals(false, statement.execute("SET application_name = 'curia'"))
        }
    }

    @Test
    fun `execute drops the rows of a statement that returns them`() {
        withConnection { connection ->
            val statement = connection.createStatement()
            assertEquals(false, statement.execute("SELECT 1"))
            assertEquals(null, statement.resultSet)
        }
    }

    /** Runs [call], which has to fail in an `OctaviusSQLException` over an `InvalidOperationException` of [reason]. */
    private fun assertWraps(reason: InvalidOperationExceptionReason, call: () -> Unit) {
        val failure = assertFailsWith<OctaviusSQLException> { call() }
        assertEquals(reason, assertIs<InvalidOperationException>(failure.wrappedException).reason)
    }

    @Test
    fun `an argument the facade refuses arrives as an OctaviusSQLException and leaves the connection open`() {
        val foreign = object : Savepoint {
            override fun getSavepointId(): Int = 1
            override fun getSavepointName(): String = "rubicon"
        }
        withConnection { connection ->
            connection.autoCommit = false
            assertWraps(InvalidOperationExceptionReason.UNWRAP_ERROR) { connection.unwrap(String::class.java) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) { connection.isValid(-1) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) { connection.abort(null) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) { connection.setSavepoint(null) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) { connection.rollback(foreign) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) { connection.releaseSavepoint(foreign) }
            assertWraps(InvalidOperationExceptionReason.INVALID_ARGUMENT) {
                connection.transactionIsolation = Connection.TRANSACTION_NONE
            }
            assertEquals(false, connection.isClosed)
        }

        val dataSource = OctaviusDataSource().apply { url = TestDatabase.URL }
        assertWraps(InvalidOperationExceptionReason.UNWRAP_ERROR) { dataSource.unwrap(String::class.java) }
    }

    @Test
    fun `a JDBC savepoint answers its name, given or generated, and refuses its id unwrapped`() {
        withConnection { connection ->
            connection.autoCommit = false
            val unnamed = connection.setSavepoint()
            val named = connection.setSavepoint("rubicon")

            assertEquals("octavius_savepoint_1", unnamed.savepointName)
            assertEquals("rubicon", named.savepointName)
            for (savepoint in listOf(unnamed, named)) {
                val exception = assertFailsWith<InvalidOperationException> { savepoint.savepointId }
                assertEquals(InvalidOperationExceptionReason.FEATURE_NOT_SUPPORTED, exception.reason)
            }
            connection.rollback()
        }
    }

    @Test
    fun `what the facade does not implement throws the driver's exception unwrapped`() {
        withConnection { connection ->
            val metaData = connection.metaData
            assertEquals(true, metaData.supportsSavepoints())
            assertEquals("PostgreSQL", metaData.databaseProductName)

            // getURL is abstract on DatabaseMetaData; the three after it are Java default methods
            val unsupported = listOf<() -> Any?>(
                { metaData.url }, { metaData.maxLogicalLobSize }, { metaData.supportsRefCursors() },
                { metaData.supportsSharding() }, { connection.createStatement().executeQuery("SELECT 1") }
            )
            for (call in unsupported) {
                val exception = assertFailsWith<InvalidOperationException> { call() }
                assertEquals(InvalidOperationExceptionReason.FEATURE_NOT_SUPPORTED, exception.reason)
            }
        }
    }
}
