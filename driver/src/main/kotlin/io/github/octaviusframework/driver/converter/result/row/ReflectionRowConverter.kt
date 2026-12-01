package io.github.octaviusframework.driver.converter.result.row

import io.github.octaviusframework.driver.converter.result.mapper.DeserializationContext
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.row.Row
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.util.reflection.MissingToken
import io.github.octaviusframework.driver.util.reflection.ReflectionCache
import io.github.octaviusframework.driver.util.reflection.instantiateDataObject
import kotlin.reflect.KClass
import kotlin.reflect.KType

internal object ReflectionRowConverter : ResultConverter<Row, Any> {

    override val supportedSourceClass = Row::class

    override fun canConvert(sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext): Boolean {
        val kClass = expectedType.classifier as? KClass<*> ?: return false
        return kClass.isData
    }

    override fun convert(source: Row, expectedType: KType, sourceType: PgType, context: DeserializationContext): Any {
        @Suppress("UNCHECKED_CAST")
        val kClass = expectedType.classifier as KClass<Any>

        val metadata = ReflectionCache.getOrCreateDataObjectMetadata(kClass)
        val rowMetadata = source.metadata

        return instantiateDataObject(kClass, metadata) { meta ->
            val columnName = meta.keyName
            val index = rowMetadata.getColumnIndexOrNull(columnName) ?: return@instantiateDataObject MissingToken
            context.convert<Any?>(source.getRaw(index), meta.type, rowMetadata.columns[index].type, columnName)
        }
    }
}
