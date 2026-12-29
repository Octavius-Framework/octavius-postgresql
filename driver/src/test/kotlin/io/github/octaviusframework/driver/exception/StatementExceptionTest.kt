package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.driver.session.TransactionState
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class StatementExceptionTest : AbstractIntegrationTest() {

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    override val schema = "CREATE TABLE curia (id INT)"

    @Test
    fun `should throw StatementException with correct position for native query syntax error`() {
        openSession().use { session ->

            val exception = assertFailsWith<StatementException> {
                // Error at 'FRO', which is at index 9, position 10
                session.createNativeQuery("SELECT * FRO senators").fetchRowStrict()
            }
            logger.error(exception) { "" }
            assertEquals(StatementExceptionReason.SYNTAX_ERROR, exception.reason)
            assertEquals(10, exception.position)

            val ctx = exception.queryContext
            assertNotNull(ctx)
            assertEquals("SELECT * FRO senators", ctx.sql)
            // For native query, dbSql is the same as sql
            assertEquals("SELECT * FRO senators", ctx.dbSql)
        }
    }

    @Test
    fun `should throw StatementException with correct position for named query syntax error`() {
        openSession().use { session ->

            val exception = assertFailsWith<StatementException> {
                // Named parameter query transforms "SELECT @param FRO senators"
                // into "SELECT $1 FRO senators"
                // The position from DB will be for the transformed query ("SELECT $1 FRO senators").
                session.createNamedQuery("SELECT @param FRO senators")
                    .fetchRow("param" to 1)
            }
            logger.error(exception) { "" }
            assertEquals(StatementExceptionReason.SYNTAX_ERROR, exception.reason)
            // The error is actually at "senators" (position 15), because PostgreSQL treats "FRO" as a column alias for $1.
            assertEquals(15, exception.position)

            val ctx = exception.queryContext
            assertNotNull(ctx)
            assertEquals("SELECT @param FRO senators", ctx.sql)
            assertEquals("SELECT $1 FRO senators", ctx.dbSql)
        }
    }

    @Test
    fun `a literal or a comment left open in a named query is refused by the parser, pointing at where it opens`() {
        openSession().use { session ->
            for (sql in listOf("SELECT @param, 'Carthago delenda est", "SELECT @param /* the gates of Janus stand open")) {
                val exception = assertFailsWith<StatementException>(sql) {
                    session.createNamedQuery(sql).fetchRow("param" to 1)
                }

                logger.error(exception) { "" }
                assertEquals(StatementExceptionReason.UNCLOSED_TOKEN, exception.reason)
                assertEquals(sql.indexOfFirst { it == '\'' || it == '/' } + 1, exception.position)

                val ctx = assertNotNull(exception.queryContext)
                assertEquals(sql, ctx.sql)
                assertNull(ctx.dbSql)
            }
        }
    }

    @Test
    fun `the caret stands under the fault past characters a String holds as two`() {
        openSession().use { session ->
            // The first is the server's to refuse, the second the parser's.
            for ((sql, fault) in listOf("SELECT '🏛🏛',\n '🦅🦅', nope" to "nope", "SELECT '🏛🏛',\n '🦅🦅', 'ave" to "'ave")) {
                val exception = assertFailsWith<StatementException>(sql) { session.createNamedQuery(sql).fetchRow() }
                assertEquals(sql.codePointCount(0, sql.indexOf(fault)) + 1, exception.position, sql)

                val (line, caret) = exception.toString().substringAfter("Error at position").lines().drop(1)
                assertEquals(fault, line.substring(caret.indexOf('^')), sql)
            }
        }
    }

    @Test
    fun `a placeholder given no value is UNDEFINED_OBJECT and the session goes on`() {
        openSession().use { session ->
            val calls = mapOf(
                "a second one in a fetch" to { session.createNativeQuery("SELECT $1::int4 + $2::int4").fetchRows(1) },
                "the only one in executeUpdate" to { session.createNativeQuery("DELETE FROM curia WHERE id = $1").executeUpdate() },
                // Through the simple protocol PostgreSQL has another code for it
                "in execute" to { session.createNativeQuery("DELETE FROM curia WHERE id = $1").execute() }
            )
            for ((call, run) in calls) {
                val exception = assertFailsWith<StatementException>(call) { run() }
                logger.error(exception) { "" }
                assertEquals(StatementExceptionReason.UNDEFINED_OBJECT, exception.reason, call)
                assertEquals(if (call == "in execute") "42P02" else "08P01", exception.sqlState, call)
                assertNotNull(exception.serverErrorMessage, call)

                assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>(), "after $call")
            }
        }
    }

    @Test
    fun `SQL holding a NUL is refused before anything is sent, however it is run`() {
        openSession().use { session ->
            // A BEGIN waits on the first statement, and must not go out ahead of a refused one
            session.autoCommit = false
            val sql = "SELECT 1 \u0000"
            val calls = mapOf(
                "fetchRows" to { session.createNativeQuery(sql).fetchRows() },
                "forEachRow" to { session.createNativeQuery(sql).forEachRow(fetchSize = 1) { } },
                "a named query" to { session.createNamedQuery(sql).fetchRows(emptyMap()) },
                "executeUpdate" to { session.createNativeQuery(sql).executeUpdate() },
                "execute" to { session.createNativeQuery(sql).execute() },
                "copyIn" to { session.copy.copyIn(sql) },
                "copyOut" to { session.copy.copyOut(sql) }
            )
            for ((call, run) in calls) {
                val exception = assertFailsWith<StatementException>(call) { run() }
                logger.error(exception) { "" }
                assertEquals(StatementExceptionReason.SYNTAX_ERROR, exception.reason, call)
                assertEquals(10, exception.position, call)
                assertNull(exception.serverErrorMessage, call)
                // The server would have failed the transaction
                assertEquals(TransactionState.IN_TRANSACTION, session.transactionState, call)

                assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>(), "after $call")
                session.rollback()
            }
        }
    }
}
