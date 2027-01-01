package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.OneClientServer
import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.exception.SessionTerminatedException
import io.github.octaviusframework.driver.exception.SessionTerminatedExceptionReason
import io.github.octaviusframework.driver.execution.QueryExecutor
import io.github.octaviusframework.driver.fatal
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.message.backend.AuthenticationMessage
import io.github.octaviusframework.driver.notice
import io.github.octaviusframework.driver.writeCString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.DataInputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What the driver makes of a session the server ends.
 *
 * The server's side of it is not a thing a real PostgreSQL does on demand in every shape - a `FATAL` followed by
 * a connection that stays open, or by a reset rather than a close - so these are played by a server that sends
 * exactly the bytes each case is about. What a real server does is in `SessionTerminatedExceptionTest`.
 */
class SessionTerminationProtocolTest {

    /** Lets one client in with `AuthenticationOk` and hands it to [conversation]. */
    private fun loggingIn(conversation: (Socket) -> Unit) = OneClientServer { socket ->
        socket.send(authenticationOk)
        conversation(socket)
    }

    private val administratorCommand = fatal("57P01", "terminating connection due to administrator command")
    private val transactionTimeout = fatal("25P04", "terminating connection due to transaction timeout")

    private fun Socket.send(bytes: ByteArray) = getOutputStream().apply { write(bytes); flush() }

    /** Reads one frontend message off [socket] - what a statement sent by the executor arrives as. */
    private fun Socket.receiveMessage() {
        val input = DataInputStream(getInputStream())
        input.readByte()
        input.skipNBytes(input.readInt() - 4L)
    }

    /**
     * A stream past login, as every stream a session holds is: it takes the `AuthenticationOk` the scripted server
     * opens with. A read timeout bounds what would otherwise be a wait for a close that never comes - the thing some
     * of these cases are about.
     */
    private fun loggedIn(port: Int): PgStream =
        PgStream("localhost", port, InetAddress.getLoopbackAddress()).also {
            it.networkTimeout = 5_000
            assertIs<AuthenticationMessage.Ok>(it.receiveMessage())
            it.startupComplete = true
        }

    private fun executorOver(stream: PgStream) = QueryExecutor(stream, null, null, logParameterValues = false)

    /** Waits for what the server sent to arrive, so a case about an idle session is not a race with it. */
    private fun awaitInput(stream: PgStream) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!stream.inputStream.hasPending()) {
            if (System.nanoTime() > deadline) fail("the scripted server's message never arrived")
            Thread.sleep(10)
        }
    }

    @Test
    fun `a FATAL ends the exchange on the message, without waiting for the connection to close`() {
        val released = CountDownLatch(1)
        loggingIn { socket ->
            socket.receiveMessage()
            socket.send(administratorCommand)
            // No ReadyForQuery follows a FATAL, and here no close does either: a driver that waited for one
            // would sit on the read until its timeout.
            released.await(10, TimeUnit.SECONDS)
        }.use { server ->
            loggedIn(server.port).use { stream ->
                val ex = assertThrows<SessionTerminatedException> { executorOver(stream).execute("SELECT 1") }

                assertEquals(SessionTerminatedExceptionReason.ADMINISTRATOR_COMMAND, ex.reason)
                assertEquals("57P01", ex.sqlState)
                assertTrue(stream.isBroken)
                assertTrue(stream.brokenBecause!!.contains("57P01"), stream.brokenBecause)
            }
            released.countDown()
        }
    }

    @Test
    fun `a FATAL followed by a reset is reported as the FATAL, not as the reset`() {
        loggingIn { socket ->
            socket.receiveMessage()
            socket.send(transactionTimeout)
            // Then an abortive close: the read after the FATAL is a reset rather than an end of stream, which
            // is what a client that writes to a backend already gone gets back. Not at once, since an abortive
            // close throws away whatever is still unsent, and the FATAL is the point.
            Thread.sleep(200)
            socket.setSoLinger(true, 0)
        }.use { server ->
            loggedIn(server.port).use { stream ->
                val ex = assertThrows<SessionTerminatedException> { executorOver(stream).execute("SELECT 1") }

                assertEquals(SessionTerminatedExceptionReason.TRANSACTION_TIMEOUT, ex.reason)
                assertEquals("25P04", ex.sqlState)
            }
        }
    }

    @Test
    fun `what the server sent between exchanges is taken in on the way into the next one`() {
        loggingIn { socket ->
            socket.send(
                message('A') { writeInt(4242); writeCString("forum"); writeCString("the Senate convenes") } +
                    notice("a word") +
                    message('S') { writeCString("TimeZone"); writeCString("Europe/Rome") }
            )
            socket.receiveMessage()
            socket.send(message('I') {} + message('Z') { writeByte('I'.code) })
            socket.getInputStream().readAllBytes()
        }.use { server ->
            loggedIn(server.port).use { stream ->
                awaitInput(stream)

                executorOver(stream).execute("")

                assertEquals("Europe/Rome", stream.parameters["TimeZone"])
                assertTrue(!stream.isBroken)
            }
        }
    }

    @Test
    fun `a connection that closes without a word is still a NetworkException`() {
        loggingIn { socket ->
            socket.receiveMessage()
        }.use { server ->
            loggedIn(server.port).use { stream ->
                val ex = assertThrows<NetworkException> { executorOver(stream).execute("SELECT 1") }

                // An end of stream here, a reset on Windows: one failure either way.
                assertEquals(NetworkExceptionReason.CONNECTION_ERROR, ex.reason)
                assertEquals(ex.details, stream.brokenBecause)
            }
        }
    }
}
