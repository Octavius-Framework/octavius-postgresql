package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.ScriptedServer
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import org.junit.jupiter.api.Test
import java.net.InetAddress
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A temporary read timeout, the one a validation probe or a poll waits under, against the one set on the stream:
 * each is what it claims to be while the other is in force, and neither overwrites the other.
 */
class PgStreamTimeoutTest {

    /** A stream to a server that takes the startup message and then says nothing at all. */
    private fun <T> silentServer(block: (PgStream) -> T): T =
        ScriptedServer(ByteArray(0)).use { server ->
            PgStream("localhost", server.port, InetAddress.getLoopbackAddress()).use { stream ->
                stream.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
                stream.flush()
                block(stream)
            }
        }

    /** How long a poll waits on the silent server before giving up, in milliseconds. */
    private fun PgStream.pollWaitMs(): Long {
        val startedAt = System.nanoTime()
        assertNull(pollMessage(0))
        return (System.nanoTime() - startedAt) / 1_000_000
    }

    @Test
    fun `a timeout set during a temporary one waits for it to end, and then takes over`() = silentServer { stream ->
        stream.networkTimeout = 5_000

        stream.withReadTimeout(100) {
            stream.networkTimeout = 600
            assertEquals(600, stream.networkTimeout)
            val waited = stream.pollWaitMs()
            assertTrue(waited < 400, "the temporary 100 ms gave way to the 600 set meanwhile: waited ${waited}ms")
        }

        assertEquals(600, stream.networkTimeout)
        val waited = stream.pollWaitMs()
        assertTrue(waited in 400..3_000, "after the temporary timeout the poll waited ${waited}ms, not the 600 set")
    }
}
