package io.github.octaviusframework.driver.auth

import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.exception.InitializationException
import io.github.octaviusframework.driver.exception.InitializationExceptionReason
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.login
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import io.github.octaviusframework.driver.readyForQuery
import io.github.octaviusframework.driver.writeCString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.DataInputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Base64
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A server that asks for credentials more than once in one login, which PostgreSQL never does. Each answer would
 * derive the SCRAM key or fetch a token again, so a server repeating its request could multiply what
 * `scramMaxIterations` allows one login to cost.
 */
class RepeatedAuthenticationTest {

    /**
     * Plays a SCRAM-SHA-256 exchange for [PASSWORD] [rounds] times in one login, each ended with a signature that
     * verifies, and then lets the client in.
     */
    private class RepeatingScramServer(rounds: Int) : AutoCloseable {
        private val serverSocket = ServerSocket(0)
        val port: Int = serverSocket.localPort

        /** How many proofs the client sent. Settled once [close] returns. */
        @Volatile
        var proofs = 0
            private set

        private val worker = thread(isDaemon = true) {
            try {
                serverSocket.accept().use { socket ->
                    val input = DataInputStream(socket.getInputStream())
                    val output = socket.getOutputStream()
                    input.skipNBytes(input.readInt() - 4L)

                    repeat(rounds) {
                        output.write(message('R') { writeInt(10); writeCString("SCRAM-SHA-256"); writeByte(0) })
                        output.flush()

                        // A SASLInitialResponse, or the Terminate of a client that refused the request.
                        if (input.readByte().toInt().toChar() != 'p') return@use
                        input.readInt()
                        while (input.readByte().toInt() != 0) { /* the mechanism name */ }
                        val clientFirstBare = String(input.readNBytes(input.readInt())).substringAfter(",,")
                        val serverFirst = "r=${clientFirstBare.substringAfter("r=")}server,s=$SALT,i=$ITERATIONS"

                        output.write(message('R') { writeInt(11); write(serverFirst.toByteArray()) })
                        output.flush()

                        if (input.readByte().toInt().toChar() != 'p') return@use
                        val clientFinal = String(input.readNBytes(input.readInt() - 4))
                        proofs++

                        val signature = ScramSha256Authenticator.computeSignatures(
                            PASSWORD, Base64.getDecoder().decode(SALT), ITERATIONS,
                            clientFirstBare, serverFirst, clientFinal.substringBeforeLast(",p=")
                        ).expectedServerSignature
                        output.write(message('R') { writeInt(12); write("v=$signature".toByteArray()) })
                        output.flush()
                    }

                    output.write(authenticationOk + readyForQuery)
                    output.flush()
                    while (input.read() != -1) { /* a Terminate, then the socket closed */ }
                }
            } catch (_: IOException) {
                // The client dropped the socket, or the test is over and closed ours
            }
        }

        override fun close() {
            serverSocket.close()
            worker.join(5_000)
        }
    }

    @Test
    fun `refuses a second SCRAM exchange after one that verified, having computed one proof`() {
        val server = RepeatingScramServer(rounds = 2)
        val ex = server.use {
            PgStream("localhost", server.port, InetAddress.getLoopbackAddress()).use { stream ->
                stream.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
                stream.flush()

                assertThrows<InitializationException> {
                    Authenticator.authenticate(
                        stream, PASSWORD, ChannelBinding.PREFER, ScramSha256Authenticator.DEFAULT_MAX_ITERATIONS,
                        null, OAuthTokenRequest("localhost", server.port, "postgres", "senatus")
                    )
                }
            }
        }

        assertEquals(InitializationExceptionReason.PROTOCOL_VIOLATION, ex.reason)
        assertTrue(ex.details!!.contains("AuthenticationSASL"), ex.details)
        assertEquals(1, server.proofs)
    }

    @Test
    fun `refuses a request for a password after AuthenticationOk`() {
        val cleartextPassword = message('R') { writeInt(3) }

        val ex = assertThrows<InitializationException> {
            login(authenticationOk + cleartextPassword + readyForQuery) { _, _ -> }
        }

        assertEquals(InitializationExceptionReason.PROTOCOL_VIOLATION, ex.reason)
        assertTrue(ex.details!!.contains("AuthenticationCleartextPassword"), ex.details)
    }

    private companion object {
        const val PASSWORD = "1234"
        const val ITERATIONS = 4096
        val SALT: String = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
    }
}
