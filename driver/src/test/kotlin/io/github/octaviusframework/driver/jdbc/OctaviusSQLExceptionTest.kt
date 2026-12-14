package io.github.octaviusframework.driver.jdbc

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.exception.SessionTerminatedExceptionReason
import io.github.octaviusframework.driver.exception.findOctaviusCause
import io.github.octaviusframework.driver.message.ServerErrorMessage
import org.junit.jupiter.api.Test
import java.sql.SQLNonTransientConnectionException
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class OctaviusSQLExceptionTest {

    @Test
    fun `it records no stack trace, leaves the wrapped exception's intact and gives it back`() {
        val wrapped = NetworkException(NetworkExceptionReason.CONNECTION_CLOSED, sqlState = "08003")

        val exception = OctaviusSQLException(wrapped)

        assertEquals(0, exception.stackTrace.size)
        assertTrue(wrapped.stackTrace.isNotEmpty())
        assertSame(wrapped, exception.wrappedException)
        assertSame(wrapped, exception.findOctaviusCause())
        assertEquals("08003", exception.sqlState)
        assertNull(exception.cause)
        assertNull(exception.nextException)
    }

    @Test
    fun `a terminated session keeps the server's code and chains the one a pool evicts on`() {
        val terminated = SessionTerminatedException(
            SessionTerminatedExceptionReason.TRANSACTION_TIMEOUT,
            "25P04",
            ServerErrorMessage(
                severity = "FATAL", localizedSeverity = "FATAL", code = "25P04",
                message = "terminating connection due to transaction timeout",
                detail = null, hint = null, position = null, internalPosition = null, internalQuery = null,
                where = null, schema = null, table = null, column = null, datatype = null, constraint = null,
                file = null, line = null, routine = null
            )
        )

        val exception = OctaviusSQLException(terminated)

        // The code that says why stays first - it is what a translator reads - and the class a pool reads to
        // evict a connection comes next, the way a driver chains the I/O failure behind a FATAL.
        assertEquals("25P04", exception.sqlState)
        val next = assertIs<SQLNonTransientConnectionException>(exception.nextException)
        assertEquals("08006", next.sqlState)
        assertTrue(next.message!!.contains("transaction timeout"), next.message)
        assertEquals(0, next.stackTrace.size)
    }
}
