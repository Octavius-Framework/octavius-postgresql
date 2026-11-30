package io.github.octaviusframework.driver.initialization

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.writeCString
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.assertTimeoutPreemptively
import java.io.DataInputStream
import java.io.IOException
import java.net.ServerSocket
import java.time.Duration
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** `loginTimeout` as the time the connect and the login take together, however the server spends it. */
class LoginDeadlineTest {

    /** Takes one startup message and answers it with a notice every 200 ms, never anything else. */
    private class ChattyServer : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort

        private val notice = message('N') {
            writeByte('S'.code); writeCString("NOTICE")
            writeByte('V'.code); writeCString("NOTICE")
            writeByte('C'.code); writeCString("00000")
            writeByte('M'.code); writeCString("the senate is still in session")
            writeByte(0)
        }

        private val worker = thread(isDaemon = true) {
            try {
                serverSocket.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    input.skipNBytes(input.readInt() - 4L)
                    val output = socket.getOutputStream()
                    while (true) {
                        output.write(notice)
                        output.flush()
                        Thread.sleep(200)
                    }
                }
            } catch (_: IOException) {
                // The client dropped the socket, or the test is over and closed ours
            } catch (_: InterruptedException) {
            }
        }

        override fun close() {
            serverSocket.close()
            worker.interrupt()
            worker.join(5_000)
        }
    }

    @Test
    fun `a server that keeps sending notices cannot hold the login past loginTimeout`() {
        // Every read finds a notice well within the second, so only a deadline over the whole login ends it.
        val ex = ChattyServer().use { server ->
            assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                assertThrows<NetworkException> {
                    OctaviusConnectionFactory.createConnection(
                        "jdbc:octavius://127.0.0.1:${server.port}/senatus?sslmode=disable&loginTimeout=1"
                    )
                }
            }
        }

        assertEquals(NetworkExceptionReason.CONNECTION_TIMEOUT, ex.reason)
        assertTrue(ex.details!!.contains("loginTimeout (1 s)"), ex.details)
    }

    @Test
    fun `a session outlives the loginTimeout it was opened under`() {
        TestDatabase.openSession { loginTimeout = 1 }.use { session ->
            Thread.sleep(1_500)
            assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
        }
    }
}
