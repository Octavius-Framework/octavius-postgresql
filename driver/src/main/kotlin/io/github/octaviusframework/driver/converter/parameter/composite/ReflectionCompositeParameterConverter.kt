package io.github.octaviusframework.driver.converter.parameter.composite

import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.util.reflection.ReflectionCache
import io.github.octaviusframework.driver.converter.parameter.mapper.ParameterConverter
import io.github.octaviusframework.driver.converter.parameter.mapper.SerializationContext
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.identifier.QualifiedName
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.type.isKnownOid
import kotlin.reflect.KClass

/**
 * Writes a registered data class as its composite, each attribute from the property of its name. A property with no
 * attribute is left out, and an attribute with no property is refused.
 */
internal object ReflectionCompositeParameterConverter : ParameterConverter<Any> {

    override val supportedClass: KClass<Any> = Any::class

    override fun canConvert(sourceClass: KClass<*>, expectedOid: Int, context: SerializationContext): Boolean {
        if (!sourceClass.isData) return false
        val registration = context.types.catalog.registeredComposites[sourceClass]
        return registration != null
    }

    override fun convert(source: Any, expectedOid: Int, context: SerializationContext): Any {
        val registration = context.types.catalog.registeredComposites[source::class] ?: error("Missing registration for composite")

        val type = if (expectedOid.isKnownOid) {
            context.types.dictionary.getBaseType(expectedOid) as PgType.Composite
        } else {
            val qName = registration
            context.types.dictionary.getPgType(context.types.resolveOid(qName.name, qName.schema)) as PgType.Composite
        }

        @Suppress("UNCHECKED_CAST")
        val metadata = ReflectionCache.getOrCreateDataObjectMetadata(
            source::class as KClass<Any>
        )

        val propertiesByKeyName = metadata.propertiesByKeyName

        val fields = arrayOfNulls<Any?>(type.attributes.size)
        var index = 0
        for ((attrName, attributeOid) in type.attributes) {
            val property = propertiesByKeyName[attrName]?.property ?: throw MappingException(
                MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING,
                "Class ${source::class.qualifiedName ?: source::class.simpleName} has no property for attribute " +
                        "'$attrName' of ${type.schema}.${type.name}. A composite is written whole, so every attribute " +
                        "needs a property, a nullable one where it is to be NULL.",
                path = mutableListOf(attrName)
            )
            val value = property.get(source)
            fields[index++] = if (value != null) context.convert(value, attributeOid, attrName) else null
        }

        return PgComposite(type, fields)
    }

    override fun getDefaultTypeName(sourceClass: KClass<*>, context: SerializationContext): QualifiedName? {
        return context.types.catalog.registeredComposites[sourceClass]
    }
}

