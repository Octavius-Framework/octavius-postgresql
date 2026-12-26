package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.driver.codec.TypeCodec
import io.github.octaviusframework.driver.codec.dynamic.DynamicContainerCodec
import io.github.octaviusframework.driver.codec.dynamic.DynamicDomainCodec
import io.github.octaviusframework.driver.codec.dynamic.DynamicEnumCodec
import io.github.octaviusframework.driver.codec.standard.*
import io.github.octaviusframework.driver.container.*
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.type.UNRESOLVED_OID
import io.github.octaviusframework.driver.util.reflection.sealedFamily
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlin.reflect.KClass

private val logger = KotlinLogging.logger {}

/** The [TypeCodec]s by OID, and the default one for each Kotlin class. Immutable. */
class CodecDictionary private constructor(
    private val codecsByOid: IntObjectMap<TypeCodec<*>>,
    private val codecsByClass: Map<KClass<*>, TypeCodec<*>>,
    private val codecToOid: Map<TypeCodec<*>, Int>,
    val registeredCodecs: List<TypeCodec<*>>,
    /** What makes each of [registeredCodecs], in the same order, for every catalog anew. */
    private val codecMakers: List<(CodecScope) -> TypeCodec<*>>,
    /** How many of [registeredCodecs], at the front, the driver ships with; the rest an application registered. */
    private val builtinCount: Int
) {
    //-------------------------------------------Construction-----------------------------------------------------------
    companion object {

        internal fun createWithBuiltins(): CodecDictionary {
            val oidMap = IntObjectMap<TypeCodec<*>>()
            val classMap = mutableMapOf<KClass<*>, TypeCodec<*>>()
            val codecToOidMap = mutableMapOf<TypeCodec<*>, Int>()
            val registeredCodecsList = mutableListOf<TypeCodec<*>>()

            fun register(codec: TypeCodec<*>) {
                registeredCodecsList.add(codec)
                if (codec.isDefaultForKotlinType) {
                    for (kClass in codec.kotlinClass.sealedFamily()) classMap[kClass] = codec
                }
                if (codec.oid != null) {
                    oidMap[codec.oid!!] = codec
                    codecToOidMap[codec] = codec.oid!!
                }
            }

            // Postgres Internal Types
            register(OidCodec)
            register(NameCodec)
            register(CharCodec)
            register(PgLsnCodec)

            // Number Types
            register(SmallIntCodec)
            register(IntCodec)
            register(BigIntCodec)
            register(RealCodec)
            register(DoubleCodec)
            register(NumericCodec)
            // Text Types
            register(TextCodec)
            register(VarcharCodec)
            register(BpcharCodec)
            register(UnknownCodec)
            // Json and XML
            register(JsonbCodec)
            register(JsonCodec)
            register(XmlCodec)
            // DateTime
            register(TimestamptzCodec)
            register(TimestampCodec)
            register(DateCodec)
            register(TimeCodec)
            register(IntervalCodec)
            // Other
            register(ByteaCodec)
            register(UuidCodec)
            register(VoidCodec)
            register(BooleanCodec)
            register(BitCodec)
            register(VarbitCodec)
            // Networking
            register(MacAddrCodec)
            register(MacAddr8Codec)
            register(InetCodec)
            register(CidrCodec)
            // Geometric Types
            register(PointCodec)
            register(LsegCodec)
            register(PathCodec)
            register(BoxCodec)
            register(PolygonCodec)
            register(LineCodec)
            register(CircleCodec)

            return CodecDictionary(
                oidMap, classMap, codecToOidMap, registeredCodecsList,
                codecMakers = registeredCodecsList.map { codec -> { codec } },
                builtinCount = registeredCodecsList.size
            )
        }
    }

    /**
     * This dictionary with the codec [create] makes registered against [dictionary]'s types.
     *
     * @throws io.github.octaviusframework.driver.exception.TypeException `TYPE_NOT_FOUND` where the codec names a
     *   schema-qualified type the catalog does not describe.
     * @throws InvalidOperationException `INVALID_ARGUMENT` where the codec declares OID `0`.
     */
    internal fun withRegisteredCodec(create: (CodecScope) -> TypeCodec<*>, dictionary: TypeDictionary): CodecDictionary {
        val result = build(codecMakers + create, dictionary)
        val codec = result.registeredCodecs.last()

        // Raised here, while the registering call is on the stack; a reload finding the same later only warns.
        if (codec.oid == null && codec.pgSchema.isNotBlank() && result.getOidForCodec(codec) == null) {
            dictionary.resolveOid(codec.pgTypeName, codec.pgSchema, searchPath = emptyList())
        }

        return result
    }

    /**
     * This dictionary over [dictionary]'s types: the registered codecs, and a generated one for every other enum and
     * container, and for every domain over a type with a codec.
     */
    internal fun buildUpdated(dictionary: TypeDictionary): CodecDictionary = build(codecMakers, dictionary)

    /**
     * Builds a dictionary whose codecs, those of [makers] and the generated ones, resolve nested values through a
     * [CodecScope] of [dictionary] and this one, so none reads another catalog.
     */
    private fun build(makers: List<(CodecScope) -> TypeCodec<*>>, dictionary: TypeDictionary): CodecDictionary {
        val scope = CodecScope(dictionary)
        val registered = makers.map { create -> create(scope) }
        val newOidMap = IntObjectMap<TypeCodec<*>>()
        val newClassMap = mutableMapOf<KClass<*>, TypeCodec<*>>()
        val newCodecToOid = mutableMapOf<TypeCodec<*>, Int>()

        for ((index, codec) in registered.withIndex()) {
            if (codec.isDefaultForKotlinType) {
                for (kClass in codec.kotlinClass.sealedFamily()) newClassMap[kClass] = codec
            }

            val declaredOid = codec.oid
            if (declaredOid == UNRESOLVED_OID) throw InvalidOperationException(
                InvalidOperationExceptionReason.INVALID_ARGUMENT,
                details = "Codec ${codec::class.simpleName ?: codec::class} declares OID 0, which PostgreSQL gives to " +
                    "no type. Leave oid null to bind the codec by its type name."
            )
            val reachable: Boolean
            if (declaredOid != null) {
                newOidMap[declaredOid] = codec
                newCodecToOid[codec] = declaredOid
                reachable = dictionary.describes(declaredOid)
            } else if (codec.pgSchema.isNotBlank()) {
                val namedOid = dictionary.findOid(codec.pgTypeName, codec.pgSchema)
                if (namedOid != null) {
                    newOidMap[namedOid] = codec
                    newCodecToOid[codec] = namedOid
                }
                reachable = namedOid != null
            } else {
                var matched = false
                dictionary.forEachType { oid, type ->
                    if (type.name == codec.pgTypeName) {
                        newOidMap[oid] = codec
                        matched = true
                    }
                }
                reachable = matched
            }

            if (!reachable && index >= builtinCount) warnUnreachable(codec, declaredOid)
        }

        dictionary.forEachType { oid, type ->
            if (!newOidMap.containsKey(oid)) {
                val codec = when (type) {
                    is PgType.Enum -> DynamicEnumCodec(oid, type.name, type.schema)
                    is PgType.Array -> DynamicContainerCodec(oid, type.name, type.schema, PgArray::class, scope)
                    is PgType.Composite -> DynamicContainerCodec(
                        oid, type.name, type.schema, PgComposite::class, scope
                    )

                    is PgType.Record -> DynamicContainerCodec(oid, type.name, type.schema, PgRecord::class, scope)
                    is PgType.Range -> DynamicContainerCodec(oid, type.name, type.schema, PgRange::class, scope)
                    is PgType.Multirange -> DynamicContainerCodec(
                        oid, type.name, type.schema, PgMultirange::class, scope
                    )

                    else -> null
                }
                if (codec != null) {
                    newOidMap[oid] = codec
                    newCodecToOid[codec] = oid
                }
            }
        }

        // A domain reads and writes through what is under it, so one with no codec there gets none either.
        dictionary.forEachType { oid, type ->
            if (type is PgType.Domain && !newOidMap.containsKey(oid) && hasCodecUnder(type, dictionary, newOidMap)) {
                val codec = DynamicDomainCodec<Any>(oid, type.name, type.schema, type.baseTypeOid, scope)
                newOidMap[oid] = codec
                newCodecToOid[codec] = oid
            }
        }

        return CodecDictionary(newOidMap, newClassMap, newCodecToOid, registered, makers, builtinCount)
            .also { scope.bind(it) }
    }

    /** Whether [codecs] holds one for the type under [domain], or for a domain on the way down to it. */
    private fun hasCodecUnder(
        domain: PgType.Domain,
        dictionary: TypeDictionary,
        codecs: IntObjectMap<TypeCodec<*>>
    ): Boolean {
        var oid = domain.baseTypeOid
        while (!codecs.containsKey(oid)) {
            if (!dictionary.describes(oid)) return false
            oid = (dictionary.getPgType(oid) as? PgType.Domain)?.baseTypeOid ?: return false
        }
        return true
    }

    //----------------------------------------------API-----------------------------------------------------------------

    /** The codec for [oid], or `null`. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getCodecByOid(oid: Int): TypeCodec<T>? {
        return codecsByOid[oid] as TypeCodec<T>?
    }

    /** The default codec for [kClass], or `null`. */
    @Suppress("UNCHECKED_CAST")
    fun <T : Any> getCodecByClass(kClass: KClass<T>): TypeCodec<T>? {
        return codecsByClass[kClass] as TypeCodec<T>?
    }

    /**
     * Warns that a registered codec binds to no type in the catalog. It stays registered, and values of that type
     * come back through another codec, in another shape.
     */
    private fun warnUnreachable(codec: TypeCodec<*>, declaredOid: Int?) {
        val name = codec::class.simpleName ?: codec::class
        if (declaredOid != null) {
            logger.warn {
                "Codec $name declares OID $declaredOid, which this database's catalog does not describe - " +
                    "nothing will reach it. A type dropped and recreated has a new OID; registering the codec " +
                    "under its type name rather than an OID survives that."
            }
        } else {
            val typeName = if (codec.pgSchema.isBlank()) codec.pgTypeName else "${codec.pgSchema}.${codec.pgTypeName}"
            logger.warn {
                "Codec $name is registered for type '$typeName', which this database's catalog does not " +
                    "describe - nothing will reach it."
            }
        }
    }

    /** The OID [codec] is bound to, or `null`. */
    fun getOidForCodec(codec: TypeCodec<*>): Int? {
        return codecToOid[codec]
    }
}
