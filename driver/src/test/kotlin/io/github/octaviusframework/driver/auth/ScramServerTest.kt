package io.github.octaviusframework.driver.auth

import io.github.octaviusframework.driver.OneClientServer
import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.exception.InitializationException
import io.github.octaviusframework.driver.exception.InitializationExceptionReason
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import io.github.octaviusframework.driver.readyForQuery
import io.github.octaviusframework.driver.skipStartupMessage
import io.github.octaviusframework.driver.writeCString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.DataInputStream
import java.net.InetAddress
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the driver makes of a SCRAM server that breaks the exchange in ways a real PostgreSQL never does: parameters
 * no key can be derived with, or a final signature that proves nothing.
 *
 * The server here stores no key for the role: it plays the exchange through, collects the client's proof, and
 * waves the login in with a signature it could not have computed.
 */
class ScramServerTest {

    /**
     * Accepts one SCRAM login, opens it with [serverFirst] made from the client's nonce, answers the proof with a
     * made-up signature, and lets the client in regardless.
     */
    private class ImpostorServer(
        serverFirst: (clientNonce: String) -> String = { "r=${it}impostor,s=$SALT,i=4096" }
    ) : AutoCloseable {
        /** Whether the client's final message, the one carrying the proof, arrived. Settled once [close] returns. */
        @Volatile
        var proofReceived = false
            private set

        private val server = OneClientServer { socket ->
            val input = DataInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            input.skipStartupMessage()

            output.write(message('R') { writeInt(10); writeCString("SCRAM-SHA-256"); writeByte(0) })
            output.flush()

            input.readByte()
            input.readInt()
            while (input.readByte().toInt() != 0) { /* the mechanism name */ }
            val clientFirst = String(input.readNBytes(input.readInt()))
            val clientNonce = clientFirst.substringAfter("r=")

            output.write(message('R') { writeInt(11); write(serverFirst(clientNonce).toByteArray()) })
            output.flush()

            // A SASLResponse, or the Terminate of a client that gave up.
            val type = input.readByte().toInt().toChar()
            input.skipNBytes(input.readInt() - 4L)
            proofReceived = type == 'p'

            val signature = Base64.getEncoder().encodeToString(ByteArray(32))
            output.write(message('R') { writeInt(12); write("v=$signature".toByteArray()) })
            output.write(authenticationOk + readyForQuery)
            output.flush()
            while (input.read() != -1) { /* a Terminate, then the socket closed */ }
        }

        val port: Int get() = server.port

        override fun close() = server.close()
    }

    private fun loginRefusedBy(
        server: ImpostorServer,
        maxIterations: Int = ScramSha256Authenticator.DEFAULT_MAX_ITERATIONS
    ): InitializationException =
        PgStream("localhost", server.port, InetAddress.getLoopbackAddress()).use { stream ->
            stream.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
            stream.flush()

            assertThrows<InitializationException> {
                Authenticator.authenticate(
                    stream, "1234", ChannelBinding.PREFER, maxIterations, null,
                    OAuthTokenRequest("localhost", server.port, "postgres", "senatus")
                )
            }
        }

    @Test
    fun `refuses a server whose final signature does not prove it knows the password`() {
        val ex = ImpostorServer().use { loginRefusedBy(it) }

        assertEquals(InitializationExceptionReason.SERVER_REJECTED_CREDENTIALS, ex.reason)
        assertTrue(ex.details!!.contains("server signature"), ex.details)
    }

    @Test
    fun `refuses an iteration count or a salt no key can be derived with as a protocol violation`() {
        val malformed = mapOf("s=$SALT,i=0" to "Iteration count", "s=,i=4096" to "Salt", "s=sal*,i=4096" to "Salt")
        for ((parameters, named) in malformed) {
            val ex = ImpostorServer { "r=${it}impostor,$parameters" }.use { loginRefusedBy(it) }

            assertEquals(InitializationExceptionReason.PROTOCOL_VIOLATION, ex.reason, parameters)
            assertTrue(ex.details!!.contains(named), ex.details)
        }
    }

    @Test
    fun `computes the proof over as many iterations as scramMaxIterations allows, and withholds it past that`() {
        fun demanding() = ImpostorServer { "r=${it}impostor,s=$SALT,i=100001" }

        val refused = demanding()
        val ex = refused.use { loginRefusedBy(it) }
        assertEquals(InitializationExceptionReason.WITHHELD_CREDENTIALS, ex.reason)
        assertTrue(ex.details!!.contains("scramMaxIterations"), ex.details)
        assertFalse(refused.proofReceived)

        // At the limit, the exchange runs on to the impostor's signature.
        val allowed = demanding()
        val ranOn = allowed.use { loginRefusedBy(it, maxIterations = 100_001) }
        assertEquals(InitializationExceptionReason.SERVER_REJECTED_CREDENTIALS, ranOn.reason)
        assertTrue(allowed.proofReceived)
    }

    private companion object {
        val SALT: String = Base64.getEncoder().encodeToString(ByteArray(16) { it.toByte() })
    }
}
