package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.backendKey
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.login
import io.github.octaviusframework.driver.readyForQuery
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

/** The read timeouts of a stream against each other, on a server that says nothing past the login. */
@Timeout(10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class PgStreamTimeoutTest {

    @Test
    fun `a wait inside a temporary read timeout ends in that timeout, not in the one set on the stream`() {
        // Over TLS isValid waits so for a notification that has arrived, and then for its own answer.
        login(authenticationOk + backendKey(4) + readyForQuery) { stream, _ ->
            stream.networkTimeout = 0

            stream.withReadTimeout(200) {
                assertNull(stream.pollMessage(1))

                val timedOut = assertFailsWith<NetworkException> { stream.receiveMessage() }
                assertEquals(NetworkExceptionReason.CONNECTION_TIMEOUT, timedOut.reason)
            }
        }
    }
}
