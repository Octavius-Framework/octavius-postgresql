package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.driver.codec.decodeSafely
import io.github.octaviusframework.driver.codec.encodeSafely
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.io.PgByteWriter

/**
 * What a codec reads and writes the values nested in its own through: the dictionaries of the catalog it was made for,
 * so a value nested in a column reads against the same catalog as the column.
 */
class CodecScope internal constructor(
    /** What the OIDs in the data mean. */
    val dictionary: TypeDictionary
) {
    /** Set once by [bind], before the catalog is published, so it is read without a lock. */
    private var bound: CodecDictionary? = null

    /**
     * What decodes them.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` while the codecs are still being made, as in the
     *   constructor of one.
     */
    val codecs: CodecDictionary
        get() = bound ?: throw InvalidOperationException(
            InvalidOperationExceptionReason.INVALID_ARGUMENT,
            details = "A CodecScope has no codecs until all of them are made. Use it from fromBinary and toBinary, " +
                "not while making the codec."
        )

    /**
     * Reads the value of the type [oid] from the [length] bytes of [data] starting at [offset].
     *
     * @throws TypeException `TYPE_NOT_FOUND` if the catalog lacks the type, `MISSING_CODEC` if it has no codec for it.
     * @throws io.github.octaviusframework.driver.exception.CodecException `DECODING` if that type's codec fails.
     */
    fun decode(oid: Int, data: ByteArray, offset: Int, length: Int): Any {
        val codec = codecs.getCodecByOid<Any>(oid)
        if (codec == null) {
            dictionary.getPgType(oid) // throws where the catalog lacks the type
            throw TypeException(TypeExceptionReason.MISSING_CODEC, oid = oid, details = "Parsing field of oid $oid")
        }
        return codec.decodeSafely(data, offset, length)
    }

    /**
     * Writes [value] to [writer] as the type [oid], without its length.
     *
     * @throws TypeException `MISSING_CODEC` if there is no codec for the type.
     * @throws io.github.octaviusframework.driver.exception.CodecException `ENCODING` if that type's codec fails.
     */
    fun encode(oid: Int, value: Any, writer: PgByteWriter) {
        val codec = codecs.getCodecByOid<Any>(oid)
            ?: throw TypeException(TypeExceptionReason.MISSING_CODEC, oid = oid, details = "Serializing value: $value")
        codec.encodeSafely(value, writer)
    }

    /**
     * Names the dictionary this scope resolves through.
     *
     * @throws IllegalStateException if it has already been named.
     */
    internal fun bind(codecs: CodecDictionary) {
        check(bound == null) { "This CodecScope is already bound to a codec dictionary" }
        bound = codecs
    }
}
