package io.github.octaviusframework.driver.notification

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A listener loop waits under a tick of its own, which notifications arriving meanwhile do not restart, and leaves the
 * session's network timeout to whoever sets it.
 */
class ListenerLoopTimeoutTest : AbstractIntegrationTest() {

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
