package io.github.octaviusframework.driver.type

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason

/**
 * A bit string, as `bit` and `varbit` hold it: [size] bits, numbered from the left. Two are equal where both the bits
 * and the size are, so `1` and `10` are not.
 */
class PgBits private constructor(
    /** Eight bits to a byte, the first one highest, and zeros after the last. */
    private val bytes: ByteArray,
    val size: Int
) {
    /**
     * [size] bits, each what [init] says for its index.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` if [size] is negative.
     */
    constructor(size: Int, init: (Int) -> Boolean) : this(pack(size, init), size)

    /**
     * Whether the bit at zero-based [index] is set.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` if [index] is outside the string.
     */
    operator fun get(index: Int): Boolean {
        if (index !in 0 until size) throw InvalidOperationException(
            InvalidOperationExceptionReason.INVALID_ARGUMENT,
            "Bit index out of bounds: $index (the bit string holds $size bits)"
        )
        return bytes[index / 8].toInt() and (0x80 ushr index % 8) != 0
    }

    override fun equals(other: Any?): Boolean =
        other is PgBits && other.size == size && other.bytes.contentEquals(bytes)

    override fun hashCode(): Int = 31 * size + bytes.contentHashCode()

    /** The bits as PostgreSQL writes them, such as `10000000`. */
    override fun toString(): String = String(CharArray(size) { if (this[it]) '1' else '0' })

    /** The bits as they go on the wire. Not a copy. */
    internal fun packed(): ByteArray = bytes

    companion object {
        /**
         * The bits [text] writes as zeros and ones.
         *
         * @throws InvalidOperationException `INVALID_ARGUMENT` if [text] holds any other character.
         */
        @JvmStatic
        fun parse(text: String): PgBits {
            if (text.any { it != '0' && it != '1' }) throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                "'$text' is not a bit string; one is written in zeros and ones alone."
            )
            return PgBits(text.length) { text[it] == '1' }
        }

        /** [size] bits over [bytes], which are kept and not copied. */
        internal fun ofPacked(bytes: ByteArray, size: Int): PgBits = PgBits(bytes, size)

        private fun pack(size: Int, init: (Int) -> Boolean): ByteArray {
            if (size < 0) throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                "A bit string cannot hold $size bits"
            )
            val bytes = ByteArray((size + 7L).div(8).toInt())
            for (i in 0 until size) {
                if (init(i)) bytes[i / 8] = (bytes[i / 8].toInt() or (0x80 ushr i % 8)).toByte()
            }
            return bytes
        }
    }
}
