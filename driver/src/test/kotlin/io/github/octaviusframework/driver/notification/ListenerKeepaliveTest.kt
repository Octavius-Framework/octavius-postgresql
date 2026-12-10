package io.github.octaviusframework.driver.notification

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * A listener loop checks that the server still answers, so a connection that dies without a word fails the loop
 * instead of leaving it to read for good.
 */
class ListenerKeepaliveTest : AbstractIntegrationTest() {

    /**
     * A proxy to the test database that, once [frozen], swallows what either side sends and closes nothing: to the
     * driver, a connection whose far end went away without a reset.
     */
    private class FreezingProxy : AutoCloseable {
        private val server = ServerSocket(0)
        private val sockets = CopyOnWriteArrayList<Socket>()

        @Volatile
        var frozen = false

        init {
            thread(isDaemon = true) {
                while (true) {
                    val client = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    val upstream = Socket(TestDatabase.HOST, TestDatabase.PORT)
                    sockets += client
                    sockets += upstream
                    pump(client, upstream)
                    pump(upstream, client)
                }
            }
        }

        private fun pump(from: Socket, to: Socket) = thread(isDaemon = true) {
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val read = from.getInputStream().read(buffer)
                    if (read < 0) break
                    if (!frozen) to.getOutputStream().write(buffer, 0, read)
                }
            } catch (_: Exception) {
                // One side closed; the test is over.
            }
        }

        fun openSession(): OctaviusSession = getOctaviusSession(
            "jdbc:octavius://localhost:${server.localPort}/${TestDatabase.DATABASE}",
            TestDatabase.properties()
        )

        override fun close() {
            server.close()
            sockets.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun `a listener loop fails once the server stops answering`() = runBlocking {
        FreezingProxy().use { proxy ->
            val session = proxy.openSession()
            session.notifications.listen("limes")
            launch {
                delay(300)
                proxy.frozen = true
            }

            val e = withTimeout(10_000) {
                assertFailsWith<NetworkException> {
                    session.notifications.runListenerLoop(100, keepalive = 1.seconds)
                }
            }
            assertEquals(NetworkExceptionReason.CONNECTION_TIMEOUT, e.reason)
            session.close()
        }
    }

    @Test
    fun `a keepalive that is not positive is refused and the session left as it was`() = runBlocking {
        val session = openSession()
        session.notifications.listen("excubiae")

        for (keepalive in listOf(Duration.ZERO, (-1).seconds)) {
            val e = assertFailsWith<InvalidOperationException> {
                session.notifications.runListenerLoop(100, keepalive = keepalive)
            }
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, e.reason)
        }

        assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
        session.close()
    }
}
