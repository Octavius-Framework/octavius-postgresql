package io.github.octaviusframework.driver.codec

import io.github.octaviusframework.driver.io.PgByteWriter
import kotlin.reflect.KClass

/** Reads and writes one PostgreSQL type's binary form as the Kotlin type [T]. */
interface TypeCodec<T : Any> {
    /** PostgreSQL type name. */
    val pgTypeName: String
    /** The type's schema. Left empty, the codec binds to every type of [pgTypeName], in any schema. */
    val pgSchema: String get() = ""

    /** The OID to bind to, in place of the name. */
    val oid: Int? get() = null
    /** The Kotlin class this codec handles. */
    val kotlinClass: KClass<T>
    /**
     * Whether a [kotlinClass] value goes out as this type where nothing names one. Covers every class below a sealed
     * one.
     */
    val isDefaultForKotlinType: Boolean get() = false

    /**
     * Reads a value from the [length] bytes of [data] starting at [offset]. The array holds the whole row and may be
     * reused for the next, so copy what you keep.
     */
    fun fromBinary(data: ByteArray, offset: Int, length: Int): T
    /** Writes [value] to [writer]. */
    fun toBinary(value: T, writer: PgByteWriter)
}

