package io.github.octaviusframework.driver.converter.parameter.mapper

import io.github.octaviusframework.driver.container.PgContainer
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.unwrappedByConversion
import io.github.octaviusframework.driver.registry.TypeCatalog
import io.github.octaviusframework.driver.registry.TypeLookup
import io.github.octaviusframework.driver.type.PgTyped
import io.github.octaviusframework.driver.type.isKnownOid
import kotlin.reflect.KClass

/**
 * Hands each bound value to the converters. One per execution, over its pinned [catalog].
 *
 * @param localConverters The query's own converters, in registration order, asked ahead of the catalog's.
 */
internal class ParameterMapper(
    catalog: TypeCatalog,
    localConverters: List<ParameterConverter<*>>?,
    types: TypeLookup
) {
    private val context = DefaultSerializationContext(catalog, localConverters, types)

    /**
     * Converts [source] for [expectedOid] into a value a codec encodes. Pass `0` if the OID is not known.
     *
     * @throws MappingException
     *   `NO_CONVERTER_FOUND` if nothing claims the value and no codec takes its class: the target's, or with no
     *   target the one for that class,
     *   `CONVERSION_ERROR` if a converter failed or returned a value no such codec takes.
     * @throws io.github.octaviusframework.driver.exception.TypeException as a conversion raised it, unwrapped.
     */
    fun convert(source: Any?, expectedOid: Int): Any? {
        if (source == null) return null
        return context.convert(source, expectedOid)
    }
}

internal class DefaultSerializationContext(
    private val catalog: TypeCatalog,
    private val localConverters: List<ParameterConverter<*>>?,
    override val types: TypeLookup
) : SerializationContext {
    /**
     * Runs [source] through the first converter that claims it, wrapping the result in [PgTyped] where the OID is
     * unknown and the converter names a type. A value nothing claims goes on as it is. Either way, a value no codec
     * takes - the known OID's, or with none known the one for its class - fails here, where the path still names it.
     */
    override fun convert(source: Any, expectedOid: Int, pathSegment: String?): Any {
        try {
            val converter = findConverterByClass(source::class, expectedOid)
            if (converter != null) {
                val result = converter.convert(source, expectedOid, this)
                // A PgContainer or a PgTyped names its own OID.
                if (result is PgTyped || result is PgContainer) return result
                if (!expectedOid.isKnownOid) {
                    val defaultType = converter.getDefaultTypeName(source::class, this)
                    if (defaultType != null) return PgTyped(result, defaultType)
                }
                rejectIfNoCodecTakesResult(converter, result, expectedOid)
                return result
            }

            // Nothing claimed the value; fail here, while the path still names it, if no codec takes it.
            rejectIfNoCodecTakes(source, expectedOid)
            return source
        } catch (e: Exception) {
            val ex = unwrappedByConversion(e) ?: MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "Error during parameter serialization: ${e.message}",
                cause = e
            )
            if (pathSegment != null) ex.path.add(pathSegment)
            throw ex
        }
    }

    private fun rejectIfNoCodecTakes(source: Any, expectedOid: Int) {
        if (!expectedOid.isKnownOid) {
            // A container or a typed value names its own OID.
            if (source is PgContainer || source is PgTyped) return
            if (catalog.codecs.getCodecByClass(source::class) != null) return

            throw MappingException(
                MappingExceptionReason.NO_CONVERTER_FOUND,
                "No converter found for source class ${source::class.qualifiedName ?: source::class}, and no " +
                        "codec encodes it: register the class (registerAutoComposite, registerEnum) or a parameter " +
                        "converter for it"
            )
        }
        val codec = catalog.codecs.getCodecByOid<Any>(expectedOid) ?: return
        if (codec.kotlinClass.isInstance(source)) return

        throw MappingException(
            MappingExceptionReason.NO_CONVERTER_FOUND,
            "No converter found for source class ${source::class.qualifiedName ?: source::class} and expected " +
                    "type ${codec.pgTypeName} (OID $expectedOid), which encodes " +
                    "${codec.kotlinClass.qualifiedName ?: codec.kotlinClass}"
        )
    }

    /** Refuses what [converter] returned if no codec takes it, so that the failure names the converter. */
    private fun rejectIfNoCodecTakesResult(converter: ParameterConverter<Any>, result: Any, expectedOid: Int) {
        val refusal = if (expectedOid.isKnownOid) {
            val codec = catalog.codecs.getCodecByOid<Any>(expectedOid) ?: return
            if (codec.kotlinClass.isInstance(result)) return
            " for type ${codec.pgTypeName} (OID $expectedOid), whose codec encodes " +
                    "${codec.kotlinClass.qualifiedName ?: codec.kotlinClass}"
        } else {
            if (catalog.codecs.getCodecByClass(result::class) != null) return
            ", which no codec encodes"
        }

        throw MappingException(
            MappingExceptionReason.CONVERSION_ERROR,
            "Converter ${converter::class.qualifiedName ?: converter::class} returned " +
                    "${result::class.qualifiedName ?: result::class}$refusal"
        )
    }

    override fun findConverter(source: Any, expectedOid: Int): ParameterConverter<Any>? =
        findConverterByClass(source::class, expectedOid)

    /** The query's converters, newest first, then the catalog's. */
    @Suppress("UNCHECKED_CAST")
    override fun findConverterByClass(sourceClass: KClass<*>, expectedOid: Int): ParameterConverter<Any>? {
        val local = localConverters
        if (local != null) {
            for (i in local.indices.reversed()) {
                val converter = local[i]
                if (converter.canConvert(sourceClass, expectedOid, this)) return converter as ParameterConverter<Any>
            }
        }
        return catalog.findParameterConverter(sourceClass, expectedOid, this)
    }
}
