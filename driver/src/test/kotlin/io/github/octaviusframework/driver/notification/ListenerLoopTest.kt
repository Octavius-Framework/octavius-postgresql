package io.github.octaviusframework.driver.notification

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * What a listener loop does to the session it runs on: it waits under a tick of its own, checks that the server still
 * answers, and hands the session back in step with the server and under the network timeout it was given.
 */
class ListenerLoopTest : AbstractIntegrationTest() {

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

    @Test
    fun `connection stays in sync after an idle listener loop`() = runBlocking {
        val session = openSession()
        session.notifications.listen("watchtower")

        // A query before the loop, so there is a previous response available to be replayed
        assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())

        val loop = launch { session.notifications.runListenerLoop(100) }
        delay(600) // several idle ticks, each one a socket timeout
        loop.cancelAndJoin()

        // Each query must get its own answer, not the previous one
        assertEquals(7, session.createNativeQuery("SELECT 7").fetchFieldStrict<Int>())
        assertEquals(42, session.createNativeQuery("SELECT 42").fetchFieldStrict<Int>())
        assertEquals(3L, session.createNativeQuery("SELECT count(*) FROM generate_series(1, 3)").fetchFieldStrict<Long>())

        session.close()
    }

    @Test
    fun `a network timeout set while a listener loop runs is the one the session keeps`() = runBlocking {
        val session = openSession()
        session.notifications.listen("watchtower")
        session.networkTimeout = 30_000

        val loop = launch { session.notifications.runListenerLoop(100) }
        delay(300)
        assertEquals(30_000, session.networkTimeout, "the loop's tick is its own wait, not the session's timeout")

        session.networkTimeout = 1_000
        loop.cancelAndJoin()

        // Under the 30 s this would finish; under the second set during the loop it cannot.
        val e = assertFailsWith<NetworkException> {
            session.createNativeQuery("SELECT pg_sleep(2)").execute()
        }
        assertEquals(NetworkExceptionReason.CONNECTION_TIMEOUT, e.reason)
        session.close()
    }

    @Test
    fun `a listener loop ends at its next tick while notifications keep arriving faster than it ticks`() = runBlocking {
        val listener = openSession()
        listener.notifications.listen("acta_diurna")
        val crier = openSession()

        val loop = launch { listener.notifications.runListenerLoop(500) }
        // A notification every 20 ms, so no 500 ms tick ever passes in silence; stops at the latest after 10 s.
        val crying = AtomicBoolean(true)
        val crierThread = thread {
            val until = System.nanoTime() + 10_000_000_000L
            while (crying.get() && System.nanoTime() < until) {
                crier.createNativeQuery("SELECT pg_notify($1, $2)")
                    .fetchField<Unit>("acta_diurna", "senatus consultum")
                Thread.sleep(20)
            }
        }
        delay(700)

        val startedAt = System.nanoTime()
        loop.cancelAndJoin()
        val tookMs = (System.nanoTime() - startedAt) / 1_000_000
        crying.set(false)
        crierThread.join()

        assertTrue(tookMs < 2_000, "the loop took ${tookMs}ms to end after cancellation")
        assertEquals(1, listener.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
        crier.close()
        listener.close()
    }
}
