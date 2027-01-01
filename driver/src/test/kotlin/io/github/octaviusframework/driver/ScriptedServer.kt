package io.github.octaviusframework.driver

import io.github.octaviusframework.driver.auth.Authenticator
import io.github.octaviusframework.driver.auth.ChannelBinding
import io.github.octaviusframework.driver.auth.OAuthTokenRequest
import io.github.octaviusframework.driver.auth.ScramSha256Authenticator
import io.github.octaviusframework.driver.io.PgStream
import io.github.octaviusframework.driver.message.frontend.StartupMessage
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Takes one client on [serverSocket], hands it to [conversation] and hangs up once that returns. A client that drops
 * the socket ends the conversation too.
 */
internal class OneClientServer(
    private val serverSocket: ServerSocket = ServerSocket(0),
    conversation: (Socket) -> Unit
) : AutoCloseable {

    val port: Int = serverSocket.localPort

    private val worker = thread(isDaemon = true) {
        try {
            serverSocket.accept().use(conversation)
        } catch (_: IOException) {
            // The client dropped the socket, or the test is over and closed ours
        }
    }

    /** Waits for the conversation to end, one with a client still to be taken in included. */
    fun awaitEnd() = worker.join(5_000)

    /** Takes no client that is not in yet, and waits for the conversation to end, so what it recorded is settled. */
    override fun close() {
        serverSocket.close()
        awaitEnd()
    }
}

/** Reads a startup message, or anything else that opens with its own length, off the stream. */
internal fun DataInputStream.skipStartupMessage() = skipNBytes(readInt() - 4L)

/**
 * Reads one startup message, answers it with [script], and then waits for the client to hang up.
 *
 * What a real PostgreSQL 18 never answers on demand - a negotiation, a parameter left out, a standby's report, a
 * refusal - is played by one of these, sending only the messages a case is about. It takes one client and takes
 * whatever that client sends first for the startup message, so the driver connects to it with `sslmode=disable`.
 */
internal class ScriptedServer(script: ByteArray) : AutoCloseable {

    /** The protocol version the startup message asked for, or `-1` while no client has come. */
    @Volatile
    var startupVersion: Int = -1
        private set

    private val server = OneClientServer { socket ->
        val input = DataInputStream(socket.getInputStream())
        val length = input.readInt()
        startupVersion = input.readInt()
        input.skipNBytes(length - 8L)
        socket.getOutputStream().apply { write(script); flush() }
        while (input.read() != -1) { /* a Terminate, then the socket closed */ }
    }

    val port: Int get() = server.port

    override fun close() = server.close()
}

/** Runs the login against [script] and hands [check] the stream it left, for what it recorded. */
internal fun login(script: ByteArray, check: (PgStream, ScriptedServer) -> Unit) {
    ScriptedServer(script).use { server ->
        PgStream("localhost", server.port, InetAddress.getLoopbackAddress()).use { stream ->
            stream.writeMessage(StartupMessage(mapOf("user" to "postgres", "database" to "senatus")))
            stream.flush()
            Authenticator.authenticate(
                stream, null, ChannelBinding.PREFER,
                ScramSha256Authenticator.DEFAULT_MAX_ITERATIONS, null,
                OAuthTokenRequest("localhost", server.port, "postgres", "senatus")
            )
            check(stream, server)
        }
    }
}

internal fun message(type: Char, body: DataOutputStream.() -> Unit): ByteArray {
    val payload = ByteArrayOutputStream().also { DataOutputStream(it).body() }.toByteArray()
    return ByteArrayOutputStream().also { out ->
        DataOutputStream(out).run {
            writeByte(type.code)
            writeInt(payload.size + 4)
            write(payload)
        }
    }.toByteArray()
}

internal fun DataOutputStream.writeCString(value: String) {
    write(value.toByteArray())
    writeByte(0)
}

internal fun negotiate(version: Int) = message('v') { writeInt(version); writeInt(0) }
internal val authenticationOk = message('R') { writeInt(0) }
internal fun parameter(name: String, value: String) = message('S') { writeCString(name); writeCString(value) }
internal fun backendKey(length: Int) = message('K') { writeInt(4242); write(ByteArray(length) { it.toByte() }) }
internal val readyForQuery = message('Z') { writeByte('I'.code) }

/** A `FATAL` error with [code] as its SQLSTATE, the way a server refuses a login. */
internal fun fatal(code: String, text: String) = message('E') {
    writeByte('S'.code); writeCString("FATAL")
    writeByte('V'.code); writeCString("FATAL")
    writeByte('C'.code); writeCString(code)
    writeByte('M'.code); writeCString(text)
    writeByte(0)
}

/** A `NOTICE` saying [text]. */
internal fun notice(text: String) = message('N') {
    writeByte('S'.code); writeCString("NOTICE")
    writeByte('V'.code); writeCString("NOTICE")
    writeByte('C'.code); writeCString("00000")
    writeByte('M'.code); writeCString(text)
    writeByte(0)
}
