package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The session's `client_encoding`, which the server converts text through both ways, against the UTF-8 the driver
 * always writes and reads it in.
 */
class ClientEncodingTest {

    @Test
    fun `a session set to an encoding other than UTF-8 is closed by the call that set it`() {
        TestDatabase.openSession().use { session ->
            // Left open, the server stores 'Kraków' sent after it as 'Krakﾃｳw', and refuses 'Żółć' as a parameter.
            val ex = assertThrows<NetworkException> {
                session.createNativeQuery("SET client_encoding = 'SJIS'").execute()
            }
            assertEquals(NetworkExceptionReason.CONNECTION_ERROR, ex.reason)
            assertTrue(ex.details!!.contains("client_encoding was set to SJIS"), ex.details)

            // Every call after it is told the same.
            val next = assertThrows<NetworkException> { session.createNativeQuery("SELECT 1").execute() }
            assertEquals(NetworkExceptionReason.CONNECTION_ERROR, next.reason)
            assertTrue(next.details!!.contains("client_encoding was set to SJIS"), next.details)
        }
    }

    @Test
    fun `a session set to UTF-8 again, however it is spelt, carries on`() {
        TestDatabase.openSession().use { session ->
            session.createNativeQuery("SET client_encoding = 'utf-8'").execute()
            assertEquals("Kraków", session.createNamedQuery("SELECT @v::text").fetchFieldStrict<String>("v" to "Kraków"))
        }
    }
}
