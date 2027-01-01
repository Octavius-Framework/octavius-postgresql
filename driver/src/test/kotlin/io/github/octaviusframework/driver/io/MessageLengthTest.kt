package io.github.octaviusframework.driver.io

import io.github.octaviusframework.driver.authenticationOk
import io.github.octaviusframework.driver.backendKey
import io.github.octaviusframework.driver.exception.NetworkException
import io.github.octaviusframework.driver.exception.NetworkExceptionReason
import io.github.octaviusframework.driver.login
import io.github.octaviusframework.driver.message
import io.github.octaviusframework.driver.readyForQuery
import io.github.octaviusframework.driver.writeCString
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * What the driver does with a message whose contents do not agree with the length it declared, and with a row that
 * does not agree with the description before it.
 *
 * A real PostgreSQL sends neither, while a stream out of step with the protocol, or anything posing as the server,
 * can send both; so they are played here by a server that sends exactly the bytes each case is about.
 */
class MessageLengthTest {

    private val loggedIn = authenticationOk + backendKey(4) + readyForQuery

    /** A `RowDescription` of two `text` columns. */
    private val nameColumns = message('T') {
        writeShort(2)
        for (name in listOf("praenomen", "nomen")) {
            writeCString(name); writeInt(0); writeShort(0); writeInt(25); writeShort(-1); writeInt(-1); writeShort(1)
        }
    }

    private fun row(vararg values: String) = message('D') {
        writeShort(values.size)
        for (value in values) {
            writeInt(value.length)
            write(value.toByteArray())
        }
    }

    /** Receives the next message on [stream], which has to break it, and returns how. */
    private fun breaks(stream: PgStream): String {
        val ex = assertThrows<NetworkException> { stream.receiveMessage() }

        assertEquals(NetworkExceptionReason.CONNECTION_ERROR, ex.reason)
        assertTrue(stream.isBroken)
        assertEquals(ex.details, stream.brokenBecause)
        return ex.details!!
    }

    @Test
    fun `a message whose length does not cover its contents exactly breaks the stream, saying how`() {
        val malformed = mapOf(
            byteArrayOf('S'.code.toByte(), 0, 0, 0, 2) + ByteArray(8)
                to "'S' message declaring 2 bytes, fewer than its own length word",
            byteArrayOf('D'.code.toByte(), 0, 0, 0, 5, 0)
                to "'D' message declaring 5 bytes, fewer than its contents take",
            message('Z') { writeByte('I'.code); writeByte(0) }
                to "'Z' message declaring 6 bytes, 1 more than its contents take"
        )
        for ((bytes, how) in malformed) {
            login(loggedIn + bytes) { stream, _ ->
                val details = breaks(stream)
                assertTrue(details.contains(how), details)
            }
        }

        // A cancel key left with -3 bytes, in a message that comes only during the login
        val shortKey = byteArrayOf('K'.code.toByte(), 0, 0, 0, 5, 0)
        val ex = assertThrows<NetworkException> { login(authenticationOk + shortKey + readyForQuery) { _, _ -> } }
        assertEquals(NetworkExceptionReason.CONNECTION_ERROR, ex.reason)
        assertTrue(ex.details!!.contains("'K' message declaring 5 bytes, fewer than its contents take"), ex.details)
    }

    @Test
    fun `a DataRow whose columns do not fill it exactly, or are not as many as described, breaks the stream`() {
        // Read on, a column past the row would run into the last row, which the shared buffer still holds behind it.
        val malformed = listOf(
            message('D') { writeShort(2); writeInt(30); write("Marcus".toByteArray()) }
                to "fewer than its columns take",
            message('D') { writeShort(2); writeInt(70_000); write(ByteArray(70_000)) }
                to "fewer than its columns take",
            message('D') { writeShort(2); writeInt(-5); writeInt(6); write("Marcus".toByteArray()) }
                to "one column -5 bytes long",
            message('D') {
                writeShort(2); writeInt(6); write("Marcus".toByteArray()); writeInt(6); write("Iunius".toByteArray())
                write(ByteArray(3))
            } to "3 more than its columns take",
            row("Marcus") to "with 1 columns where its RowDescription has 2"
        )
        assertAll(malformed.map { (bad, how) ->
            {
                login(loggedIn + nameColumns + row("Gaius", "Iulius") + bad) { stream, _ ->
                    repeat(2) { stream.receiveMessage() }
                    val details = breaks(stream)

                    assertTrue(details.contains("'D' message declaring ${bad.size - 1} bytes, $how"), details)
                }
            }
        })
    }

    @Test
    fun `a row the heap has no room for breaks the stream rather than leave it halfway through the message`() {
        // Left as it was, the stream would give the next exchange the row's own bytes as messages.
        val huge = byteArrayOf('D'.code.toByte(), 0x7f, -1, -1, -1, 0, 2) + ByteArray(64)
        login(loggedIn + nameColumns + huge) { stream, _ ->
            stream.receiveMessage()
            assertThrows<OutOfMemoryError> { stream.receiveMessage() }

            assertTrue(stream.isBroken)
            assertEquals("A message was left half-read, so the connection was closed", stream.brokenBecause)
            val next = assertThrows<NetworkException> { stream.beginExchange() }
            assertEquals(NetworkExceptionReason.CONNECTION_ERROR, next.reason)
        }
    }

    @Test
    fun `a DataRow with no RowDescription before it breaks the stream`() {
        val completed = message('C') { writeCString("SELECT 1") }
        val failed = message('E') {
            for ((field, value) in listOf('S' to "ERROR", 'V' to "ERROR", 'C' to "42P01", 'M' to "no senatus")) {
                writeByte(field.code)
                writeCString(value)
            }
            writeByte(0)
        }
        // Before any, after the result it described was complete, and after an exchange that ended in an error.
        val leads = listOf(
            ByteArray(0) to 0,
            nameColumns + row("Gaius", "Iulius") + completed to 3,
            nameColumns + failed + readyForQuery to 3
        )
        assertAll(leads.map { (lead, messages) ->
            {
                login(loggedIn + lead + row("Marcus", "Iunius")) { stream, _ ->
                    repeat(messages) { stream.receiveMessage() }
                    val details = breaks(stream)

                    assertTrue(details.contains("with no RowDescription before it"), details)
                }
            }
        })
    }
}
