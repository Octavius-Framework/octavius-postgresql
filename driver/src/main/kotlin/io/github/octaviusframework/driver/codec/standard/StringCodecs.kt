package io.github.octaviusframework.driver.codec.standard

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec

internal object TextCodec : TypeCodec<String> {
    override val pgTypeName = "text"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 25
    override val kotlinClass = String::class
    override val isDefaultForKotlinType = true

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        String(data, offset, length, Charsets.UTF_8)
    override fun toBinary(value: String, writer: PgByteWriter) {
        writer.writeBytes(value.toByteArray(Charsets.UTF_8))
    }
}

internal object VarcharCodec : TypeCodec<String> {
    override val pgTypeName = "varchar"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1043
    override val kotlinClass = String::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}

internal object BpcharCodec : TypeCodec<String> {
    override val pgTypeName = "bpchar"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 1042
    override val kotlinClass = String::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}

internal object UnknownCodec : TypeCodec<String> {
    override val pgTypeName = "unknown"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 705
    override val kotlinClass = String::class
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}


internal object JsonbCodec : TypeCodec<String> {
    override val pgTypeName = "jsonb"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 3802
    override val kotlinClass = String::class

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String {
        val version = data[offset]
        return if (version == 1.toByte()) {
            String(data, offset + 1, length - 1, Charsets.UTF_8)
        } else {
            error("Unsupported jsonb version byte: $version")
        }
    }

    override fun toBinary(value: String, writer: PgByteWriter) {
        writer.writeByte(1.toByte())
        writer.writeBytes(value.toByteArray(Charsets.UTF_8))
    }
}

internal object JsonCodec : TypeCodec<String> {
    override val pgTypeName = "json"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 114
    override val kotlinClass = String::class

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        String(data, offset, length, Charsets.UTF_8)

    override fun toBinary(value: String, writer: PgByteWriter) {
        writer.writeBytes(value.toByteArray(Charsets.UTF_8))
    }
}

internal object XmlCodec : TypeCodec<String> {
    override val pgTypeName = "xml"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 142
    override val kotlinClass = String::class

    override fun fromBinary(data: ByteArray, offset: Int, length: Int): String =
        TextCodec.fromBinary(data, offset, length)
    override fun toBinary(value: String, writer: PgByteWriter) = TextCodec.toBinary(value, writer)
}
