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
    override val fromBinary: (ByteArray, Int, Int) -> Int = { data, offset, _ -> data.getIntBE(offset) }
    override val toBinary: (Int, PgByteWriter) -> Unit = { value, writer ->
        writer.writeInt(value)
    }
}

internal object NameCodec : TypeCodec<String> {
    override val pgTypeName = "name"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 19
    override val kotlinClass = String::class
    override val fromBinary = TextCodec.fromBinary
    override val toBinary = TextCodec.toBinary
}

internal object CharCodec : TypeCodec<String> {
    override val pgTypeName = "char"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 18
    override val kotlinClass = String::class
    override val fromBinary = TextCodec.fromBinary
    override val toBinary = TextCodec.toBinary
}

internal object PgLsnCodec : TypeCodec<PgLsn> {
    override val pgTypeName = "pg_lsn"
    override val pgSchema: String = "pg_catalog"
    override val oid: Int = 3220
    override val kotlinClass = PgLsn::class
    override val isDefaultForKotlinType = true
    override val fromBinary: (ByteArray, Int, Int) -> PgLsn = { data, offset, _ -> PgLsn(data.getLongBE(offset)) }
    override val toBinary: (PgLsn, PgByteWriter) -> Unit = { value, writer ->
        writer.writeLong(value.value)
    }
}