package io.github.octaviusframework.driver.converter.result.composite

import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.converter.result.mapper.DeserializationContext
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.util.reflection.requireStringKeys
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.typeOf


internal object MapCompositeConverter : ResultConverter<PgComposite, Map<String, Any?>> {

    override val supportedSourceClass = PgComposite::class

    override fun canConvert(sourceClass: KClass<*>, expectedType: KType, sourceType: PgType, context: DeserializationContext): Boolean {
        val kClass = expectedType.classifier as? KClass<*> ?: return false
        return kClass == Map::class
    }

    override fun convert(source: PgComposite, expectedType: KType, sourceType: PgType, context: DeserializationContext): Map<String, Any?> {
        requireStringKeys(expectedType, "A composite is keyed by its attribute names")
        val valueType = expectedType.arguments.getOrNull(1)?.type ?: typeOf<Any?>()
        return source.attributesAsMap(valueType, context)
    }
}

/** Every attribute by name, in declaration order, each converted to [valueType] through [context]. */
internal fun PgComposite.attributesAsMap(valueType: KType, context: DeserializationContext): Map<String, Any?> {
    val names = attributeNames
    val result = LinkedHashMap.newLinkedHashMap<String, Any?>(names.size)
    for (index in names.indices) {
        val attributeName = names[index]
        result[attributeName] = context.convert(get<Any?>(index), valueType, getAttributeOid(index), attributeName)
    }
    return result
}