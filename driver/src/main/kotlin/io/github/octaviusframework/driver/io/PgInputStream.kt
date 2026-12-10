package io.github.octaviusframework.driver.io

import java.io.EOFException
import java.io.InputStream
import java.nio.charset.StandardCharsets

/**
 * A buffered reader of protocol primitives: bytes, big-endian integers, C strings. Between [startMessage] and
 * [endMessage] it reads within one message and fails through [outOfStep] on a read past its end, before waiting or
 * allocating for it.
 *
 * @param outOfStep Raises the failure for a [tag] message of [length] whose contents do not agree with it, [how].
 */
internal class PgInputStream(
    private var inputStream: InputStream,
    private val outOfStep: (tag: Char, length: Int, how: String) -> Nothing
) {
    private val buffer = ByteArray(8192)
    private var position = 0
    private var limit = 0

    // Reused for C strings.
    private var stringBuffer = ByteArray(256)

    // The message being read, for the failure; outside one, nothing bounds a read.
    private var messageTag = ' '
    private var messageLength = 0
    private var messageLeft = Int.MAX_VALUE

    /**
     * Swaps the underlying stream for the TLS upgrade. Plaintext still buffered is dropped, since only an intermediary
     * could have sent any after the server's `S`.
     */
    fun changeStream(newStream: InputStream) {
        this.inputStream = newStream
        this.position = 0
        this.limit = 0
    }

    /**
     * Bounds the reads that follow to the body of a [tag] message whose length word, read already, is [length]; one
     * below 4, fewer bytes than the length word itself, fails at once.
     */
    fun startMessage(tag: Char, length: Int) {
        messageTag = tag
        messageLength = length
        if (length < 4) outOfStep(tag, length, "fewer than its own length word")
        messageLeft = length - 4
    }

    /** Ends the bound [startMessage] set, failing if part of the body was left unread. */
    fun endMessage() {
        val left = messageLeft
        messageLeft = Int.MAX_VALUE
        if (left != 0) outOfStep(messageTag, messageLength, "$left more than its contents take")
    }

    /** Counts [count] bytes against the message being read. */
    private fun take(count: Int) {
        if (count < 0 || count > messageLeft) outOfStep(messageTag, messageLength, "fewer than its contents take")
        messageLeft -= count
    }

    private fun ensure(count: Int) {
        if (limit - position >= count) return

        val remaining = limit - position
        if (remaining > 0) {
            System.arraycopy(buffer, position, buffer, 0, remaining)
        }
        position = 0
        limit = remaining

        while (limit < count) {
            val read = inputStream.read(buffer, limit, buffer.size - limit)
            if (read == -1) throw EOFException()
            limit += read
        }
    }

    private fun fillBuffer() {
        // Advanced only after the read succeeds, so a polling timeout replays nothing.
        val read = inputStream.read(buffer, 0, buffer.size)
        if (read == -1) {
            position = 0
            limit = 0
            throw EOFException()
        }
        position = 0
        limit = read
    }

    /** Whether a read would find something without waiting; over TLS, only what is already decrypted counts. */
    fun hasPending(): Boolean = position < limit || inputStream.available() > 0

    /**
     * Reads one byte, refilling the buffer if it is spent. Counted only once read, so the polling timeouts of a
     * listener waiting for a message's tag never use up the bound.
     */
    fun readByte(): Byte {
        if (messageLeft == 0) outOfStep(messageTag, messageLength, "fewer than its contents take")
        if (position >= limit) {
            fillBuffer()
        }
        messageLeft--
        return buffer[position++]
    }

    /** Reads a big-endian 32-bit integer. */
    fun readInt(): Int {
        take(4)
        ensure(4)
        val b1 = buffer[position++].toInt() and 0xFF
        val b2 = buffer[position++].toInt() and 0xFF
        val b3 = buffer[position++].toInt() and 0xFF
        val b4 = buffer[position++].toInt() and 0xFF
        return (b1 shl 24) or (b2 shl 16) or (b3 shl 8) or b4
    }

    /** Reads a big-endian 16-bit integer. */
    fun readShort(): Short {
        take(2)
        ensure(2)
        val b1 = buffer[position++].toInt() and 0xFF
        val b2 = buffer[position++].toInt() and 0xFF
        return ((b1 shl 8) or b2).toShort()
    }

    /** Fills [bytes] with exactly [length] bytes, or fails at the end of the stream. */
    fun readFully(bytes: ByteArray, length: Int = bytes.size) {
        take(length)
        copyInto(bytes, length)
    }

    private fun copyInto(bytes: ByteArray, length: Int) {
        var offset = 0
        var remaining = length
        while (remaining > 0) {
            val available = limit - position
            if (available > 0) {
                val toCopy = minOf(available, remaining)
                System.arraycopy(buffer, position, bytes, offset, toCopy)
                position += toCopy
                offset += toCopy
                remaining -= toCopy
            }
            if (remaining > 0) {
                fillBuffer()
            }
        }
    }

    /** Reads past exactly [length] bytes without an array for them. */
    fun skip(length: Int) {
        take(length)
        var remaining = length
        while (remaining > 0) {
            val available = limit - position
            if (available > 0) {
                val toSkip = minOf(available, remaining)
                position += toSkip
                remaining -= toSkip
            }
            if (remaining > 0) {
                fillBuffer()
            }
        }
    }

    /** Reads exactly [length] bytes, allocating for them only once they fit in the message. */
    fun readBytes(length: Int): ByteArray {
        take(length)
        val array = ByteArray(length)
        copyInto(array, length)
        return array
    }

    /** Reads a zero-terminated UTF-8 string, whose terminator must come before the message ends. */
    fun readCString(): String {
        var length = 0
        while (true) {
            if (messageLeft == 0) outOfStep(messageTag, messageLength, "fewer than its contents take")
            if (position >= limit) {
                fillBuffer()
            }
            val end = position + minOf(limit - position, messageLeft)

            var nullIndex = -1
            for (i in position until end) {
                if (buffer[i] == 0.toByte()) {
                    nullIndex = i
                    break
                }
            }

            if (nullIndex != -1) {
                val chunkLen = nullIndex - position
                ensureStringBuffer(length + chunkLen)
                System.arraycopy(buffer, position, stringBuffer, length, chunkLen)
                length += chunkLen
                messageLeft -= chunkLen + 1
                position = nullIndex + 1
                break
            } else {
                val chunkLen = end - position
                ensureStringBuffer(length + chunkLen)
                System.arraycopy(buffer, position, stringBuffer, length, chunkLen)
                length += chunkLen
                messageLeft -= chunkLen
                position = end
            }
        }
        return String(stringBuffer, 0, length, StandardCharsets.UTF_8)
    }

    private fun ensureStringBuffer(neededSize: Int) {
        if (neededSize > stringBuffer.size) {
            var newSize = stringBuffer.size * 2
            while (newSize < neededSize) {
                newSize *= 2
            }
            val newBuffer = ByteArray(newSize)
            System.arraycopy(stringBuffer, 0, newBuffer, 0, stringBuffer.size)
            stringBuffer = newBuffer
        }
    }
}
