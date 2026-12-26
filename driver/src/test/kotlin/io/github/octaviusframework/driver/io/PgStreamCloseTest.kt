package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.OneClientServer
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import io.github.octaviusframework.driver.skipStartupMessage
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.net.InetAddress
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue

/**
 * What a closing stream sends: Terminate where nothing else is using the connection, and nothing where another thread
 * is in an exchange, whose writes would land in the same buffer as the Terminate.
 */
class PgStreamCloseTest {

    /** Takes the startup message, then keeps every byte the client sends after it until the socket closes. */
    private class RecordingServer : AutoCloseable {
        private val bytes = ByteArrayOutputStream()

        private val server = OneClientServer { socket ->
            val input = DataInputStream(socket.getInputStream())
            input.skipStartupMessage()
            while (true) {
                val b = input.read()
                if (b == -1) break
                bytes.write(b)
            }
        }

        val port: Int get() = server.port

        /** What came after the startup message, once the client has hung up. */
        fun received(): ByteArray {
            server.awaitEnd()
            return bytes.toByteArray()
        }

        override fun close() = server.close()
    }

    private fun openStream(server: RecordingServer) =
        PgStream("localhost", server.port, InetAddress.getLoopbackAddress()).also {
            it.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
            it.flush()
        }

    @Test
    fun `close sends Terminate where no exchange is running`() {
        RecordingServer().use { server ->
            openStream(server).close()
            assertContentEquals(TERMINATE, server.received())
        }
    }

    @Test
    fun `close from another thread during an exchange drops the socket without writing into its buffer`() {
        RecordingServer().use { server ->
            val stream = openStream(server)
            val inExchange = CountDownLatch(1)
            val closed = CountDownLatch(1)

            val exchange = thread {
                stream.lock.withLock {
                    inExchange.countDown()
                    closed.await(5, TimeUnit.SECONDS)
                }
            }
            assertTrue(inExchange.await(5, TimeUnit.SECONDS), "the exchange never started")

            stream.close()
            closed.countDown()
            exchange.join()

            assertContentEquals(ByteArray(0), server.received())
        }
    }

    private companion object {
        val TERMINATE = byteArrayOf('X'.code.toByte(), 0, 0, 0, 4)
    }
}
