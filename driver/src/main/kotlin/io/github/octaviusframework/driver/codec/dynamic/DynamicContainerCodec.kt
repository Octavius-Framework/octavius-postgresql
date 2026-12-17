package io.github.octaviusframework.driver.codec.dynamic

import io.github.octaviusframework.driver.io.PgByteWriter
import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.container.PgContainer
import io.github.octaviusframework.driver.registry.CodecScope
import kotlin.reflect.KClass

/** Reads and writes an array, composite, range, multirange or record through [ContainerCodec]. */
internal class DynamicContainerCodec<T : PgContainer>(
    override val oid: Int,
    override val pgTypeName: String,
    override val pgSchema: String,
    override val kotlinClass: KClass<T>,
    private val scope: CodecScope
) : TypeCodec<T> {

    override val isDefaultForKotlinType = false

    @Suppress("UNCHECKED_CAST")
    override fun fromBinary(data: ByteArray, offset: Int, length: Int): T =
        ContainerCodec.parseContainer(data, offset, oid, scope) as T

    override fun toBinary(value: T, writer: PgByteWriter) {
        ContainerCodec.serializeContainer(value, writer, scope)
    }
}
