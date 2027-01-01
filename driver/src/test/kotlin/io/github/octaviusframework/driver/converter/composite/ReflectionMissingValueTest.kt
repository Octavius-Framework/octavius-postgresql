package io.github.octaviusframework.driver.converter.composite

import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.converter.result.composite.ReflectionCompositeConverter
import io.github.octaviusframework.driver.converter.result.mapper.ResultMapper
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.registry.CatalogHolder
import io.github.octaviusframework.driver.registry.TypeManager
import io.github.octaviusframework.driver.type.PgType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.reflect.typeOf

/**
 * Only a default value stands in for an *absent* attribute, nullable or not. SQL `NULL` is a value: it reaches a
 * nullable property as `null` and fails a non-nullable one, whether or not a default is declared.
 *
 * |                        | attribute absent             | present, value is NULL       |
 * |------------------------|------------------------------|------------------------------|
 * | `String`               | REQUIRED_ATTRIBUTE_MISSING   | REQUIRED_ATTRIBUTE_MISSING   |
 * | `String?`              | REQUIRED_ATTRIBUTE_MISSING   | null                         |
 * | `String? = null`       | null                         | null                         |
 * | `String = "unknown"`   | "unknown"                    | REQUIRED_ATTRIBUTE_MISSING   |
 * | `String? = "unknown"`  | "unknown"                    | null                         |
 */
class ReflectionMissingValueTest {

    data class Required(val cognomen: String, val province: String)
    data class Nullable(val cognomen: String, val province: String?)
    data class NullDefaulted(val cognomen: String, val province: String? = null)
    data class Defaulted(val cognomen: String, val province: String = "unknown")
    data class NullableDefaulted(val cognomen: String, val province: String? = "unknown")

    private val textOid = 1

    /** Declares `province` - the value stored in it may still be NULL. */
    private val withProvince = PgType.Composite(
        10, "with_province", "public",
        LinkedHashMap(mapOf("cognomen" to textOid, "province" to textOid))
    )

    /** Does not declare `province` at all. */
    private val withoutProvince = PgType.Composite(
        11, "without_province", "public",
        LinkedHashMap(mapOf("cognomen" to textOid))
    )

    private val registry = CatalogHolder().apply {
        update { it.withTypes(
            mapOf(
                textOid to PgType.Base(textOid, "text", "public"),
                10 to withProvince,
                11 to withoutProvince
            )
        ) }
    }

    private val typeManager = TypeManager(registry).apply {
        registerAutoComposite<Required>("required_t", "public")
        registerAutoComposite<Nullable>("nullable_t", "public")
        registerAutoComposite<NullDefaulted>("null_defaulted_t", "public")
        registerAutoComposite<Defaulted>("defaulted_t", "public")
        registerAutoComposite<NullableDefaulted>("nullable_defaulted_t", "public")
    }

    private val mapper = ResultMapper(registry.catalog, listOf(ReflectionCompositeConverter), typeManager.lookup)

    private fun composite(type: PgType.Composite, values: Map<String, Any?>) =
        PgComposite(type, type.attributes.map { (name, _) -> values[name] }.toTypedArray())

    private inline fun <reified T : Any> fromComposite(type: PgType.Composite, values: Map<String, Any?>): T =
        mapper.deserialize(composite(type, values), typeOf<T>(), type)

    private val cicero = mapOf<String, Any?>("cognomen" to "Cicero")

    private fun assertMissingProvince(block: () -> Any?) {
        val ex = assertThrows<MappingException> { block() }
        assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, ex.reason)
        assertTrue(ex.path.contains("province"), "expected 'province' in path, got ${ex.path}")
    }

    @Test
    fun `an absent attribute takes the property's default, and fails a property without one`() {
        assertMissingProvince { fromComposite<Required>(withoutProvince, cicero) }
        assertMissingProvince { fromComposite<Nullable>(withoutProvince, cicero) }

        assertEquals(NullDefaulted("Cicero", null), fromComposite<NullDefaulted>(withoutProvince, cicero))
        assertEquals(Defaulted("Cicero", "unknown"), fromComposite<Defaulted>(withoutProvince, cicero))
        assertEquals(NullableDefaulted("Cicero", "unknown"), fromComposite<NullableDefaulted>(withoutProvince, cicero))
    }

    @Test
    fun `a NULL is a value, null in a nullable property and a failure in any other, whatever the default`() {
        val nowhere = cicero + ("province" to null)
        assertMissingProvince { fromComposite<Required>(withProvince, nowhere) }
        assertMissingProvince { fromComposite<Defaulted>(withProvince, nowhere) }

        assertEquals(Nullable("Cicero", null), fromComposite<Nullable>(withProvince, nowhere))
        assertEquals(NullDefaulted("Cicero", null), fromComposite<NullDefaulted>(withProvince, nowhere))
        assertEquals(NullableDefaulted("Cicero", null), fromComposite<NullableDefaulted>(withProvince, nowhere))
    }
}
