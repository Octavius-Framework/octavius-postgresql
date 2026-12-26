package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.io.getIntBE
import io.github.octaviusframework.driver.type.PgBits

internal object BitCodec : TypeCodec<PgBits> {
    override val pgTypeName = "bit"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1560
    override val kotlinClass = PgBits::class
    override val isDefaultForKotlinType = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): PgBits =
        PgBits.ofPacked(data.copyOfRange(offset + 4, offset + length), data.getIntBE(offset))

    override fun toBinary(value: PgBits, writer: PgByteWriter) {
        writer.writeInt(value.size)
        writer.writeBytes(value.packed())
    }
}

internal object VarbitCodec : TypeCodec<PgBits> {
    override val pgTypeName = "varbit"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1562
    override val kotlinClass = PgBits::class

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): PgBits =
        BitCodec.fromBinary(data, offset, length)
    override fun toBinary(value: PgBits, writer: PgByteWriter) = BitCodec.toBinary(value, writer)
}
