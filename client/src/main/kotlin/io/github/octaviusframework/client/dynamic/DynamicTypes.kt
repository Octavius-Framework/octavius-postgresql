package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.annotation.PgDynamicType
import io.github.octaviusframework.client.OctaviusClient
import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.converter.parameter.mapper.ParameterConverter
import io.github.octaviusframework.driver.converter.parameter.mapper.SerializationContext
import io.github.octaviusframework.driver.converter.result.mapper.DeserializationContext
import io.github.octaviusframework.driver.converter.result.mapper.ResultConverter
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.identifier.QualifiedName
import io.github.octaviusframework.driver.registry.TypeCatalog
import io.github.octaviusframework.driver.registry.TypeLookup
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.type.isKnownOid
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.modules.SerializersModule
import kotlinx.serialization.serializer
import java.lang.reflect.Modifier
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.reflect.KClass
import kotlin.reflect.KType
import kotlin.reflect.full.createType
import kotlin.reflect.full.isSubclassOf

/** The name of the composite type, in the schema it is expected in. */
private const val DYNAMIC_DTO_NAME = "dynamic_dto"
private const val DYNAMIC_DTO_SCHEMA = "public"

/** Its two attributes, as [DYNAMIC_DTO_DDL] declares them. */
private const val TYPE_NAME_ATTRIBUTE = "type_name"
private const val DATA_PAYLOAD_ATTRIBUTE = "data_payload"

/**
 * Held while a registration installs the converters its database still lacks. One for the whole JVM, since
 * nothing here can tell databases apart; never held across a round trip.
 */
private val installLock = ReentrantLock()

/**
 * The statements that create the `dynamic_dto` type and its constructors, harmless to run twice. Put them in a
 * migration.
 */
const val DYNAMIC_DTO_DDL: String = $$"""
DO $do$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_type t
        JOIN pg_namespace n ON n.oid = t.typnamespace
        WHERE t.typname = 'dynamic_dto' AND n.nspname = 'public'
    ) THEN
        CREATE TYPE public.dynamic_dto AS (
            type_name    text,
            data_payload jsonb
        );
    END IF;
END
$do$;

CREATE OR REPLACE FUNCTION public.dynamic_dto(p_type_name text, p_data jsonb)
    RETURNS public.dynamic_dto AS $fn$
    SELECT ROW(p_type_name, p_data)::public.dynamic_dto;
$fn$ LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE;

CREATE OR REPLACE FUNCTION public.to_dynamic_dto(p_type_name text, p_value anyelement)
    RETURNS public.dynamic_dto AS $fn$
    SELECT ROW(p_type_name, pg_catalog.to_jsonb(p_value))::public.dynamic_dto;
$fn$ LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE;

CREATE OR REPLACE FUNCTION public.to_dynamic_dto(p_type_name text, p_value text)
    RETURNS public.dynamic_dto AS $fn$
    SELECT ROW(p_type_name, pg_catalog.to_jsonb(p_value))::public.dynamic_dto;
$fn$ LANGUAGE sql IMMUTABLE STRICT PARALLEL SAFE"""

/**
 * The discriminator [kClass] declares, for the overloads that take no name.
 *
 * @throws InvalidOperationException `INVALID_ARGUMENT` where the class carries no [PgDynamicType].
 */
@PublishedApi
internal fun declaredTypeNameOf(kClass: KClass<*>): String =
    kClass.annotations.filterIsInstance<PgDynamicType>().firstOrNull()?.name
        ?: throw InvalidOperationException(
            InvalidOperationExceptionReason.INVALID_ARGUMENT,
            details = "${kClass.simpleName} carries no @PgDynamicType and was registered without a " +
                "type name; one or the other has to say what the database calls it."
        )

/**
 * The `dynamic_dto` types this client knows, and where they are registered.
 *
 * A `dynamic_dto` carrying a registered name reads as that class, several names read as the supertype asked for,
 * and an instance of a registered class is written as a `dynamic_dto` as it is. A class registered as a composite
 * too is refused where nothing declares which of the two it goes in as; `withPgType` names one. The name is
 * stated at registration or by [PgDynamicType], never derived from the class: it is stored in the data, and
 * a renamed class must still read it.
 *
 * ```kotlin
 * db.dynamicTypes.register<LandGrant>("land_grant")
 * db.dynamicTypes.register<MilitaryPension>("military_pension")
 *
 * db.insertInto("veterans").values(listOf("id", "benefit"))
 *     .executeUpdate("id" to 1, "benefit" to LandGrant("Gallia", 120))
 *
 * val benefits: List<Benefit> = db.select("benefit").from("veterans").fetchFields()
 * ```
 *
 * A registration belongs to the database, not to this client, so it is done at startup: every client on the
 * database reads the same names, and every payload goes through the one [Json] set by [useJson].
 */
class DynamicTypes internal constructor(private val client: OctaviusClient) {

    /**
     * A read handle on the driver's type catalog, taken the first time something here needs one. Detached, so it
     * holds no connection.
     */
    @Volatile
    private var typeLookupHandle: TypeLookup? = null

    /**
     * The current catalog. Two threads arriving first may each open a session for a handle; both handles read
     * the database's one catalog, so it does not matter which is kept.
     */
    private fun catalog(): TypeCatalog =
        (typeLookupHandle ?: client.execute { typeManager.detached() }.also { typeLookupHandle = it }).catalog

    /** Registers [T], which has to be `@Serializable`, under [typeName]. */
    inline fun <reified T : Any> register(typeName: String) {
        register(T::class, serializerOf(T::class) { serializer<T>() }, typeName)
    }

    /**
     * Registers [T], which has to be `@Serializable`, under the name its [PgDynamicType] declares. The
     * overloads taking a name ignore the annotation.
     */
    inline fun <reified T : Any> register() {
        register(T::class, serializerOf(T::class) { serializer<T>() }, declaredTypeNameOf(T::class))
    }

    /**
     * Registers [kClass] with [serializer], for a caller that found the class rather than named it.
     *
     * @throws InvalidOperationException `INVALID_ARGUMENT` where the name is blank, the name is taken by another
     * class, or the class is registered under another name.
     */
    fun <T : Any> register(kClass: KClass<T>, serializer: KSerializer<T>, typeName: String) {
        if (typeName.isBlank()) {
            throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                details = "${kClass.simpleName} was registered under a blank type name."
            )
        }

        val registration = Registration(typeName, kClass, serializer)
        updateRegistry { it.with(registration) }
    }

    /**
     * Sets the [Json] every `dynamic_dto` payload on this database is written and read with, for every client on
     * it and every class, registered before or after. The last call wins, as with any registration in the
     * driver's type catalog.
     *
     * Until it is called, that is
     * [octaviusSnakeCaseJson][io.github.octaviusframework.serializer.octaviusSnakeCaseJson]: strict, keying each
     * property by its name in `snake_case` as the driver does a column, and carrying the serializers a
     * `@Contextual BigDecimal` or date needs. Build another on it, or on
     * [octaviusJson][io.github.octaviusframework.serializer.octaviusJson] for keys that are the Kotlin property
     * names, so those serializers stay. One query can bring its own through [resultConverter].
     */
    fun useJson(json: Json) {
        updateRegistry { it.withJson(json) }
    }

    /**
     * Replaces the database's registry with what [change] makes of it. The converters go in once per database,
     * ahead of the registry they read, so nothing is ever registered with nothing to answer for it. The lock keeps
     * two first changes from installing two pairs; it is taken inside the session, so nothing holding it waits on
     * a pool.
     */
    private fun updateRegistry(change: (DynamicRegistry) -> DynamicRegistry) {
        client.execute {
            // Primed while a session is open anyway.
            this@DynamicTypes.typeLookupHandle = typeManager.detached()

            installLock.withLock {
                if (typeManager.catalog.attachment(DynamicRegistry::class) == null) {
                    typeManager.registerResultConverter(DynamicDtoResultConverter(null))
                    typeManager.registerParameterConverter(DynamicDtoParameterConverter(null))
                }
                typeManager.attach(DynamicRegistry::class) { change(it ?: DynamicRegistry.EMPTY) }
            }
        }
    }

    /** What [find] finds for [kClass], refused as `INVALID_ARGUMENT` where kotlinx.serialization has nothing. */
    @PublishedApi
    internal inline fun <S> serializerOf(kClass: KClass<*>, find: () -> S): S = try {
        find()
    } catch (e: IllegalArgumentException) {
        throw InvalidOperationException(
            InvalidOperationExceptionReason.INVALID_ARGUMENT,
            details = "${kClass.simpleName} cannot be registered as a dynamic type: ${e.message}"
        )
    }

    /** Registers [kClass], which has to be `@Serializable`, with the serializer its type resolves to. */
    @Suppress("UNCHECKED_CAST")
    fun register(kClass: KClass<*>, typeName: String) {
        val serializer = serializerOf(kClass) { serializer(kClass.createType()) } as KSerializer<Any>
        register(kClass as KClass<Any>, serializer, typeName)
    }

    /** Registers [kClass], which has to be `@Serializable`, under the name its [PgDynamicType] declares. */
    fun register(kClass: KClass<*>) {
        register(kClass, declaredTypeNameOf(kClass))
    }

    /**
     * A read converter for the registered types that decodes payloads with [json] instead of the one [useJson] set,
     * for a query whose payloads are shaped differently - built with `jsonb_build_object`, or by another service.
     * Register it on that query alone with
     * [registerResultConverter][io.github.octaviusframework.client.query.RunnableQuery.registerResultConverter].
     *
     * ```kotlin
     * db.select("benefit").from("veterans")
     *     .registerResultConverter(db.dynamicTypes.resultConverter(snakeCaseJson))
     *     .fetchFields<Benefit>()
     * ```
     */
    fun resultConverter(json: Json): ResultConverter<*, *> = DynamicDtoResultConverter(json)

    /**
     * The write-side mirror of [resultConverter], registered on a query with
     * [registerParameterConverter][io.github.octaviusframework.client.query.RunnableQuery.registerParameterConverter].
     */
    fun parameterConverter(json: Json): ParameterConverter<*> = DynamicDtoParameterConverter(json)

    /**
     * Contextual serializers writing each registered enum in JSON under its PostgreSQL label, as the driver
     * writes it in an enum column, instead of under the Kotlin constant's name.
     *
     * Every conversion here folds them in already, whatever [Json] it was given. This is for a [Json] built
     * elsewhere - an HTTP layer, a `jsonb` column written through the driver:
     *
     * ```kotlin
     * val api = Json {
     *     serializersModule = octaviusSerializersModule + db.dynamicTypes.enumSerializers
     * }
     * ```
     *
     * `@Contextual` on the property selects one; the enum needs no `@Serializable`. It holds the enums registered
     * when it is read, so take it once startup has registered them all. Reading it may open a session.
     */
    val enumSerializers: SerializersModule
        get() = catalog().let { (it.attachment(DynamicRegistry::class) ?: DynamicRegistry.EMPTY).json.module(it) }
}

/**
 * Writes a registered class as the `dynamic_dto` composite. Builds the `PgComposite` directly rather than through
 * the driver's reflective path, which would allocate a map per parameter.
 */
private class DynamicDtoParameterConverter(overrideJson: Json?) : ParameterConverter<Any> {

    /** Set only where this converter was made for one query. */
    private val enumAwareJson = overrideJson?.let { EnumAwareJson(it) }

    override val supportedClass: KClass<Any> = Any::class

    override fun canConvert(sourceClass: KClass<*>, expectedOid: Int, context: SerializationContext): Boolean {
        // A composite is already what this would make, so one read earlier goes back as it came.
        if (sourceClass == PgComposite::class) return false

        // A known destination type - a composite attribute, an array element, a PgTyped value - decides.
        if (expectedOid.isKnownOid) {
            val target = context.types.dictionary.getBaseType(expectedOid)
            return target.name == DYNAMIC_DTO_NAME && target.schema == DYNAMIC_DTO_SCHEMA
        }

        // With none declared, a registered class is claimed. One registered as a composite too is claimed as well,
        // so convert refuses it naming both types, rather than the composite path taking it on a guess.
        val registry = context.types.catalog.attachment(DynamicRegistry::class) ?: return false
        return registry.forClass(sourceClass) != null || isSealedOver(registry, sourceClass)
    }

    /**
     * Whether [kClass] is sealed over a registered class. No value is of such a class: it is asked about for the
     * element an empty list declares. Whether it is abstract goes first, which costs a value's own class least.
     */
    private fun isSealedOver(registry: DynamicRegistry, kClass: KClass<*>): Boolean =
        Modifier.isAbstract(kClass.java.modifiers) && kClass.isSealed && registry.anyFits(kClass)

    /** `dynamic_dto`, for an empty list; `null` for a class that is a registered composite too and could be either. */
    override fun getDefaultTypeName(sourceClass: KClass<*>, context: SerializationContext): QualifiedName? =
        if (context.types.catalog.registeredComposites[sourceClass] != null) null
        else QualifiedName(DYNAMIC_DTO_SCHEMA, DYNAMIC_DTO_NAME)

    override fun convert(source: Any, expectedOid: Int, context: SerializationContext): Any {
        val registry = context.types.catalog.attachment(DynamicRegistry::class) ?: DynamicRegistry.EMPTY
        // Reached only where dynamic_dto is declared: with no type declared, canConvert claims registered classes.
        val registration = registry.forClass(source::class)
            ?: throw MappingException(
                MappingExceptionReason.NO_CONVERTER_FOUND,
                details = "${source::class.simpleName} cannot be written as $DYNAMIC_DTO_SCHEMA.$DYNAMIC_DTO_NAME, " +
                    "which takes an instance of a registered dynamic type or a PgComposite read earlier. A class of " +
                    "your own meant to go there is registered at startup with dynamicTypes.register."
            )

        val alsoComposite =
            if (expectedOid.isKnownOid) null else context.types.catalog.registeredComposites[source::class]
        if (alsoComposite != null) {
            throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "${source::class.simpleName} is registered both as the composite $alsoComposite and as " +
                    "the dynamic type '${registration.name}', and nothing declares which this value goes in " +
                    "as: name it with withPgType(\"${alsoComposite.name}\", \"${alsoComposite.schema}\") or " +
                    "withPgType(\"$DYNAMIC_DTO_NAME\", \"$DYNAMIC_DTO_SCHEMA\")."
            )
        }

        val composite = context.types.containers.createComposite(DYNAMIC_DTO_NAME, DYNAMIC_DTO_SCHEMA)
        composite[TYPE_NAME_ATTRIBUTE] = registration.name
        composite[DATA_PAYLOAD_ATTRIBUTE] =
            registration.encode(source, (enumAwareJson ?: registry.json).resolve(context.types.catalog))
        return composite
    }
}

/**
 * Turns a `dynamic_dto` composite into the registered class its `type_name` names. On that type [canConvert] also
 * claims every data class no registration fits, which the driver would otherwise build from `type_name` and
 * `data_payload`; [convert] refuses it with the value in hand to name in its message.
 */
private class DynamicDtoResultConverter(overrideJson: Json?) : ResultConverter<PgComposite, Any> {

    /** Set only where this converter was made for one query. */
    private val enumAwareJson = overrideJson?.let { EnumAwareJson(it) }

    override val supportedSourceClass: KClass<PgComposite> = PgComposite::class

    override fun canConvert(
        sourceClass: KClass<*>,
        expectedType: KType,
        sourceType: PgType,
        context: DeserializationContext
    ): Boolean {
        if (sourceType.name != DYNAMIC_DTO_NAME || sourceType.schema != DYNAMIC_DTO_SCHEMA) return false
        val kClass = expectedType.classifier as? KClass<*> ?: return false
        if (kClass.isData) return true
        return context.types.catalog.attachment(DynamicRegistry::class)?.anyFits(kClass) ?: false
    }

    override fun convert(
        source: PgComposite,
        expectedType: KType,
        sourceType: PgType,
        context: DeserializationContext
    ): Any {
        val typeName = source.get<String?>(TYPE_NAME_ATTRIBUTE)
            ?: throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "A dynamic_dto carried no type_name, so there is nothing to say what it is.",
                path = mutableListOf(TYPE_NAME_ATTRIBUTE)
            )

        val payload = when (val raw = source.get<Any?>(DATA_PAYLOAD_ATTRIBUTE)) {
            is String -> raw
            null -> throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "The dynamic_dto named '$typeName' carried no data_payload.",
                path = mutableListOf(DATA_PAYLOAD_ATTRIBUTE)
            )
            else -> throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "The data_payload of the dynamic_dto named '$typeName' came as ${raw::class.simpleName}, " +
                    "where its JSON text was expected; the codec registered for jsonb decides what it comes as.",
                path = mutableListOf(DATA_PAYLOAD_ATTRIBUTE)
            )
        }

        val registry = context.types.catalog.attachment(DynamicRegistry::class) ?: DynamicRegistry.EMPTY
        val registration = registry.forName(typeName)
            ?: throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "No class is registered for the dynamic type '$typeName'. Register it at startup with " +
                    "dynamicTypes.register<YourClass>().",
                path = mutableListOf(TYPE_NAME_ATTRIBUTE)
            )

        // The class is known from the name alone, so a row of the wrong class is refused before its payload is read.
        val expectedClass = expectedType.classifier as? KClass<*>
        if (expectedClass != null && expectedClass != Any::class && !registration.kClass.isSubclassOf(expectedClass)) {
            throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "The column holds a '$typeName', which maps to ${registration.kClass.simpleName}, " +
                    "and that is not a ${expectedClass.simpleName}."
            )
        }

        return try {
            registration.decode(payload, (enumAwareJson ?: registry.json).resolve(context.types.catalog))
        } catch (e: Exception) {
            throw MappingException(
                MappingExceptionReason.CONVERSION_ERROR,
                details = "The payload of dynamic type '$typeName' does not fit " +
                    "${registration.kClass.simpleName}.",
                cause = e
            )
        }
    }
}
