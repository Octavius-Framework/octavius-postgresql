package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.io.getIntBE
import io.github.octaviusframework.driver.io.getLongBE
import io.github.octaviusframework.driver.type.PgLsn

internal object OidCodec : TypeCodec<Int> {
    override val pgTypeName = "oid"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 26
    override val kotlinClass = Int::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): Int = data.getIntBE(offset)
    override fun toBinary(value: Int, writer: PgByteWriter) {
        writer.writeInt(value)
    }
}

internal object NameCodec : TypeCodec<String> {
    override val pgTypeName = "name"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 19
    override val kotlinClass = String::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}

internal object CharCodec : TypeCodec<String> {
    override val pgTypeName = "char"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 18
    override val kotlinClass = String::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}

internal object PgLsnCodec : TypeCodec<PgLsn> {
    override val pgTypeName = "pg_lsn"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 3220
    override val kotlinClass = PgLsn::class
    override val isDefaultForKotlinType = true
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): PgLsn = PgLsn(data.getLongBE(offset))
    override fun toBinary(value: PgLsn, writer: PgByteWriter) {
        writer.writeLong(value.value)
    }
}