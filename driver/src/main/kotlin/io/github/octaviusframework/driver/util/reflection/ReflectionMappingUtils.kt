package io.github.octaviusframework.driver.util.reflection

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import java.lang.reflect.InvocationTargetException
import kotlin.reflect.KClass
import kotlin.reflect.KParameter
import kotlin.reflect.KType

/** What a value resolver returns for a name the source does not hold, as opposed to a `NULL`. */
object MissingToken

/**
 * Refuses a [mapType] whose key type takes no `String`, for a row or a composite, which are keyed by their names.
 * A star projection and a class `String` belongs to, such as `Any`, pass.
 *
 * @param keyedBy Opens the message: what the map is keyed by.
 * @throws MappingException `CONVERSION_ERROR` naming [mapType].
 */
internal fun requireStringKeys(mapType: KType, keyedBy: String) {
    val keyType = mapType.arguments.getOrNull(0)?.type ?: return
    val keyClass = keyType.classifier as? KClass<*>
    if (keyClass != null && keyClass.java.isAssignableFrom(String::class.java)) return

    throw MappingException(
        MappingExceptionReason.CONVERSION_ERROR,
        "$keyedBy, so it reads into a Map with String keys, not $keyType: ask for Map<String, ...> instead of $mapType"
    )
}

/**
 * Builds a data class from [metadata], each parameter's value from [resolveValue]. A [MissingToken] takes the
 * declared default, and nothing else; a `NULL` is a value, which a default never replaces. What the class throws as
 * it is built comes out as it was.
 *
 * @param kClass Named in the exception only.
 * @throws MappingException `REQUIRED_ATTRIBUTE_MISSING` if a property is missing and declares no default, or is
 *   `NULL` and not nullable, `CONVERSION_ERROR` before any value is resolved if the primary constructor is private.
 */
fun <T : Any> instantiateDataObject(
    kClass: KClass<T>,
    metadata: DataObjectClassMetadata<T>,
    resolveValue: (ConstructorParamMetadata<T>) -> Any?
): T {
    if (metadata.constructorIsPrivate) throw MappingException(
        MappingExceptionReason.CONVERSION_ERROR,
        details = "Class ${kClass.qualifiedName ?: kClass.simpleName} has a private primary constructor, which " +
                "reflective mapping does not call. Register a ResultConverter that builds it through its factory."
    )

    val properties = metadata.constructorProperties
    // In constructor order, MissingToken standing for a parameter its declared default is to cover.
    val args = arrayOfNulls<Any?>(properties.size)
    var defaultsNeeded = false

    for (i in properties.indices) {
        val meta = properties[i]
        val param = meta.parameter

        when (val result = resolveValue(meta)) {
            // Nothing in the result set under this name: only a declared default covers it.
            MissingToken -> {
                if (!param.isOptional) throw MappingException(
                    MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING,
                    "Missing attribute '${meta.keyName}' for $kClass, whose property declares no default to stand " +
                            "in for it" + if (meta.type.isMarkedNullable) ". Declare `= null` to read it as null." else "",
                    path = mutableListOf(meta.keyName)
                )
                args[i] = MissingToken
                defaultsNeeded = true
            }
            // Present and NULL: a value
            null -> {
                if (!meta.type.isMarkedNullable) {
                    throw MappingException(
                        MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING,
                        "Null value for non-nullable attribute '${meta.keyName}' for $kClass",
                        path = mutableListOf(meta.keyName)
                    )
                }
            }
            else -> args[i] = result
        }
    }

    try {
        if (!defaultsNeeded) return metadata.constructor.call(*args)

        // Only callBy can leave a parameter out for its default to fill, and it takes the arguments by parameter.
        val byParameter = HashMap<KParameter, Any?>(properties.size * 2)
        for (i in properties.indices) {
            if (args[i] !== MissingToken) byParameter[properties[i].parameter] = args[i]
        }
        return metadata.constructor.callBy(byParameter)
    } catch (e: InvocationTargetException) {
        // What the class itself threw, such as a `require` in its `init`.
        throw e.targetException
    }
}

/**
 * This data class's constructor properties by their `snake_case` names or their
 * [PgName][io.github.octaviusframework.annotation.PgName], without the keys in [excludeKeys]. A list or a set goes in
 * as a read-only view equal to it that keeps the element class its property declares, so an empty one goes out as the
 * array an `Array` of that declared type would.
 *
 * @throws InvalidOperationException `INVALID_ARGUMENT` if the class is not a data class.
 */
fun <T : Any> T.toDataMap(
    vararg excludeKeys: String
): Map<String, Any?> {
    @Suppress("UNCHECKED_CAST")
    val kClass = this::class as KClass<T>
    val metadata = ReflectionCache.getOrCreateDataObjectMetadata(kClass)
    
    val exclusionSet = if (excludeKeys.isNotEmpty()) excludeKeys.toSet() else emptySet()

    return metadata.constructorProperties.mapNotNull { meta ->
        val keyName = meta.keyName
        if (keyName in exclusionSet) {
            return@mapNotNull null
        }
        val value = meta.property.get(this)
        val elementClass = meta.elementClass
        if (elementClass == null || value == null) return@mapNotNull keyName to value

        // Only a property that declares a collection has an element class.
        keyName to DeclaredCollection.of(value as Collection<*>, elementClass)
    }.associate { it }
}
