package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.serializer.octaviusSnakeCaseJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlin.reflect.KClass
import kotlin.reflect.full.isSubclassOf

/**
 * The `dynamic_dto` names a database knows, the class each stands for and the [json] their payloads go through,
 * attached to the driver's type catalog, since a discriminator stored in the data has to mean the same class to
 * every client on the database. It is replaced and dropped with the catalog, and pinned for an execution with the
 * converters reading it.
 *
 * @property json What every payload is written and read with, unless a query brings its own.
 */
internal class DynamicRegistry private constructor(
    private val byName: Map<String, Registration<*>>,
    private val byClass: Map<KClass<*>, Registration<*>>,
    val json: EnumAwareJson
) {
    /** The registration a stored discriminator names. */
    fun forName(name: String): Registration<*>? = byName[name]

    /** The registration for exactly [kClass]. */
    fun forClass(kClass: KClass<*>): Registration<*>? = byClass[kClass]

    /** Whether any registered class fits [kClass], so a read as a supertype works. */
    fun anyFits(kClass: KClass<*>): Boolean =
        kClass == Any::class || byClass.keys.any { it.isSubclassOf(kClass) }

    /** This registry with every payload going through [json], the classes already registered among them. */
    fun withJson(json: Json): DynamicRegistry = DynamicRegistry(byName, byClass, EnumAwareJson(json))

    /**
     * This registry with [registration] in it. The same class under the same name again changes nothing.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` where the name or the class is taken otherwise.
     */
    fun with(registration: Registration<*>): DynamicRegistry {
        val name = registration.name
        val kClass = registration.kClass

        val underName = byName[name]
        if (underName != null && underName.kClass != kClass) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                details = "The dynamic type name '$name' is already registered for ${underName.kClass.displayName}; " +
                    "${kClass.displayName} cannot take it as well."
            )
        }

        val existing = byClass[kClass] ?: return DynamicRegistry(
            byName + (name to registration),
            byClass + (kClass to registration),
            json
        )

        if (existing.name != name) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                details = "${kClass.displayName} is already registered as the dynamic type '${existing.name}'; it " +
                    "cannot go under '$name' as well."
            )
        }
        return this
    }

    companion object {
        val EMPTY = DynamicRegistry(emptyMap(), emptyMap(), EnumAwareJson(octaviusSnakeCaseJson))
    }
}

private val KClass<*>.displayName: String get() = qualifiedName ?: simpleName ?: toString()

/**
 * One class registered as a `dynamic_dto`.
 *
 * @property name The discriminator, as the database stores it.
 */
internal class Registration<T : Any>(
    val name: String,
    val kClass: KClass<T>,
    private val serializer: KSerializer<T>
) {
    /** The payload as JSON text, which is what the `jsonb` codec encodes. */
    @Suppress("UNCHECKED_CAST")
    fun encode(value: Any, json: Json): String = json.encodeToString(serializer, value as T)

    fun decode(payload: String, json: Json): Any = json.decodeFromString(serializer, payload)
}
