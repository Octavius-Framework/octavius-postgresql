package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.io.getLongBE
import kotlin.uuid.Uuid

internal object BooleanCodec : TypeCodec<Boolean> {
    override val pgTypeName = "bool"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 16
    override val kotlinClass = Boolean::class
    override val isDefaultForKotlinType = true
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): Boolean = data[offset].toInt() != 0
    override fun toBinary(value: Boolean, writer: PgByteWriter) {
        writer.writeByte(if (value) 1.toByte() else 0.toByte())
    }
}


internal object ByteaCodec : TypeCodec<ByteArray> {
    override val pgTypeName = "bytea"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 17
    override val kotlinClass = ByteArray::class
    override val isDefaultForKotlinType = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): ByteArray =
        data.copyOfRange(offset, offset + length)
    override fun toBinary(value: ByteArray, writer: PgByteWriter) {
        writer.writeBytes(value)
    }
}

internal object VoidCodec : TypeCodec<Unit> {
    override val pgTypeName = "void"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 2278
    override val kotlinClass = Unit::class
    override val isDefaultForKotlinType = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int) {}
    override fun toBinary(value: Unit, writer: PgByteWriter) {
        throw IllegalArgumentException("Cannot send Unit/void as parameter")
    }
}

internal object UuidCodec : TypeCodec<Uuid> {
    override val pgTypeName = "uuid"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 2950
    override val kotlinClass = Uuid::class
    override val isDefaultForKotlinType = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): Uuid =
        Uuid.fromLongs(data.getLongBE(offset), data.getLongBE(offset + 8))

    override fun toBinary(value: Uuid, writer: PgByteWriter) {
        value.toLongs { msb, lsb ->
            writer.writeLong(msb)
            writer.writeLong(lsb)
        }
    }
}

