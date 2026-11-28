package io.github.octaviusframework.driver.notification

import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A polling loop waits under a tick of its own, and leaves the session's network timeout to whoever sets it. */
class PollingLoopTimeoutTest : AbstractIntegrationTest() {

    @Test
    fun `a network timeout set while a polling loop runs is the one the session keeps`() = runBlocking {
        val session = openSession()
        session.notifications.listen("watchtower")
        session.networkTimeout = 30_000

        val loop = launch { session.notifications.startPollingListenerLoop(100) }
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
}
