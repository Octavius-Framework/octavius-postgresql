package io.github.octaviusframework.driver.transaction

import io.github.octaviusframework.driver.auth.Authenticator
import io.github.octaviusframework.driver.auth.ChannelBinding
import io.github.octaviusframework.driver.auth.OAuthTokenRequest
import io.github.octaviusframework.driver.auth.ScramSha256Authenticator
import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.backendKey
import io.github.octaviusframework.driver.exception.ExecutionAbortedException
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.jdbc.OctaviusConnection
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import io.github.octaviusframework.driver.properties.ServerAddress
import io.github.octaviusframework.driver.readyForQuery
import io.github.octaviusframework.driver.registry.DatabaseKey
import io.github.octaviusframework.driver.writeCString
import org.junit.jupiter.api.Test
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * A cancel request names no statement, so it can hit the `BEGIN` sent ahead of one. A real server cannot be made to
 * cancel exactly that, so one is played here.
 */
class CancelDuringBeginTest {

    /** Cancels the first `BEGIN` it gets, runs everything else, and keeps a cancel request open until [answerCancel]. */
    private class CancellingServer : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort

        /** The SQL of every statement that arrived. */
        val statements = CopyOnWriteArrayList<String>()
        val cancelArrived = CountDownLatch(1)
        val answerCancel = CountDownLatch(1)

        init {
            thread(isDaemon = true) {
                try {
                    while (true) serverSocket.accept().let { thread(isDaemon = true) { serve(it) } }
                } catch (_: IOException) {
                    // The test is over
                }
            }
        }

        private fun serve(socket: Socket) = socket.use {
            val input = DataInputStream(socket.getInputStream())
            val first = ByteArray(input.readInt() - 4).also(input::readFully)
            if (DataInputStream(first.inputStream()).readInt() == CANCEL_REQUEST) {
                cancelArrived.countDown()
                answerCancel.await(10, TimeUnit.SECONDS)
            } else {
                try {
                    socket.getOutputStream().write(authenticationOk + backendKey(32) + readyForQuery)
                    while (true) answer(input, socket)
                } catch (_: IOException) {
                    // The client is done
                }
            }
        }

        private fun answer(input: DataInputStream, socket: Socket) {
            val tag = input.readByte().toInt().toChar()
            val body = String(ByteArray(input.readInt() - 4).also(input::readFully))
            when (tag) {
                'Q' -> statements += body.substringBefore('\u0000')
                'P' -> statements += body.split('\u0000')[1]
            }
            val answer = when (tag) {
                'Q' if statements.toList() == listOf("BEGIN") -> cancelled + readyForQuery
                'Q' -> complete("BEGIN") + ready('T')
                'S' -> message('n') { } + complete("INSERT 0 1") + ready('T')
                else -> return
            }
            socket.getOutputStream().write(answer)
        }

        private fun complete(tag: String) = message('C') { writeCString(tag) }
        private fun ready(status: Char) = message('Z') { writeByte(status.code) }
        private val cancelled = message('E') {
            for ((field, value) in listOf('S' to "ERROR", 'V' to "ERROR", 'C' to "57014", 'M' to "canceling statement")) {
                writeByte(field.code)
                writeCString(value)
            }
            writeByte(0)
        }

        override fun close() = serverSocket.close()

        private companion object {
            const val CANCEL_REQUEST = 80877102
        }
    }

    private fun connect(server: CancellingServer): OctaviusConnection {
        val stream = PgStream("localhost", server.port, InetAddress.getLoopbackAddress())
        stream.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
        stream.flush()
        Authenticator.authenticate(
            stream, null, ChannelBinding.PREFER, ScramSha256Authenticator.DEFAULT_MAX_ITERATIONS, null,
            OAuthTokenRequest("localhost", server.port, "postgres", "senatus")
        )
        val key = DatabaseKey(setOf(ServerAddress("localhost", server.port)), "senatus")
        return OctaviusConnection(stream, key, null, null, false)
    }

    @Test
    fun `a BEGIN cancelled by a request on its way takes the statement behind it along`() {
        CancellingServer().use { server ->
            val connection = connect(server)
            connection.autoCommit = false
            val cancelling = thread { connection.cancelQuery() }
            assertTrue(server.cancelArrived.await(10, TimeUnit.SECONDS))

            assertFailsWith<ExecutionAbortedException> {
                connection.queryExecutor.executeUpdate("INSERT INTO senators VALUES (1)")
            }
            assertEquals(listOf("BEGIN"), server.statements.toList())

            server.answerCancel.countDown()
            cancelling.join()
            assertEquals(1, connection.queryExecutor.executeUpdate("INSERT INTO senators VALUES (2)"))
            assertEquals(listOf("BEGIN", "BEGIN", "INSERT INTO senators VALUES (2)"), server.statements.toList())
            connection.close()
        }
    }
}
