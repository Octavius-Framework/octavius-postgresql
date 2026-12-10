package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.message.frontend.ParseMessage
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A message the driver stops writing halfway, which whatever it wrote next would otherwise complete. */
class HalfWrittenMessageTest {

    @Test
    fun `a message stopped halfway closes the connection, and every call after it is told why`() {
        TestDatabase.openSession().use { session ->
            // More parameter types than the message counts in 16 bits, so its tag, length and SQL are written before
            // it stops. The executor refuses such a statement before writing anything; this goes around it.
            val unchecked = ParseMessage("", "SELECT 1", IntArray(65536))
            val ex = assertThrows<NetworkException> { session.octaviusConnection.stream.writeMessage(unchecked) }
            assertEquals(NetworkExceptionReason.CONNECTION_ERROR, ex.reason)

            val next = assertThrows<NetworkException> { session.createNativeQuery("SELECT 1").execute() }
            assertEquals(NetworkExceptionReason.CONNECTION_ERROR, next.reason)
            assertTrue(next.details!!.contains("half-written"), next.details)
        }
    }
}
