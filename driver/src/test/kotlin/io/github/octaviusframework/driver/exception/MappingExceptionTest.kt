package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.driver.converter.result.array.CollectionArrayConverter
import io.github.octaviusframework.driver.converter.result.composite.ReflectionCompositeConverter
import io.github.octaviusframework.driver.converter.result.mapper.ResultMapper
import io.github.octaviusframework.driver.registry.CatalogHolder
import io.github.octaviusframework.driver.type.PgType
import io.github.octaviusframework.driver.container.ArrayDimension
import io.github.octaviusframework.driver.container.PgArray
import io.github.octaviusframework.driver.container.PgComposite
import io.github.octaviusframework.driver.identifier.QualifiedName
import io.github.octaviusframework.driver.registry.TypeManager
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.reflect.typeOf
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class MappingExceptionTest {
    companion object {
        val logger = KotlinLogging.logger {}
    }

    private val dummyRegistry = CatalogHolder().apply {
        update { it.withTypes(mapOf(
            1 to PgType.Base(1, "dummy", "public"),
            2 to PgType.Array(2, "dummy_array", "public", 1)
        )) }
        update { it.withComposite(Castra::class, QualifiedName("", "castra")) }
        update { it.withComposite(Legionary::class, QualifiedName("", "legionary")) }
        update { it.withComposite(Legion::class, QualifiedName("", "legion")) }
    }

    private fun createComposite(attributes: Map<String, Any?>): PgComposite {
        val type = PgType.Composite(1, "dummy", "public", LinkedHashMap(attributes.keys.associateWith { 1 }))
        val fields = attributes.values.toTypedArray()
        return PgComposite(type, fields)
    }

    private fun createArray(elements: List<Any?>): PgArray {
        return PgArray(
            arrayOid = 2,
            elementOid = 1,
            dimensions = listOf(ArrayDimension(elements.size, 1)),
            elements = elements.toMutableList()
        )
    }

    data class Castra(val river: String, val province: String)
    data class Legionary(val name: String, val age: Int, val castra: Castra)
    data class Legion(val name: String, val legionaries: List<Legionary>)

    @Test
    fun `a missing attribute deep inside a composite is named by its whole path`() {
        val deserializer = ResultMapper(
            dummyRegistry.catalog,
            listOf(ReflectionCompositeConverter, CollectionArrayConverter),
            TypeManager(dummyRegistry).lookup
        )

        // create valid legionary
        val titus = createComposite(
            mapOf(
                "name" to "Titus Flaminius",
                "age" to 20,
                "castra" to createComposite(mapOf("river" to "Rhenus", "province" to "Germania Superior"))
            )
        )
        // create invalid legionary (castra is missing province)
        val marcus = createComposite(
            mapOf(
                "name" to "Marcus Petronius",
                "age" to 25,
                "castra" to createComposite(mapOf("river" to "Danuvius")) // missing 'province'
            )
        )

        val array = createArray(listOf(titus, marcus))
        val legionComposite = createComposite(mapOf("name" to "Legio XIV Gemina", "legionaries" to array))

        val ex = assertFailsWith<MappingException> {
            deserializer.deserialize<Legion>(legionComposite, typeOf<Legion>(), legionComposite.type)
        }
        logger.error(ex) {}

        val details = ex.getDetailedMessage()
        // The path is rendered by OctaviusException, alongside the query context and for the same reason:
        // every layer writes to it, not only the mapper that raised this.
        val rendered = ex.toString()
        assertTrue(rendered.contains("PATH: legionaries -> [1] -> castra -> province"), "Expected path missing, got: $rendered")
        assertTrue(details.contains("Missing attribute 'province'"), "Expected missing attribute message, got: $details")
    }

    @Test
    fun `a NULL under a non-nullable property deep inside a composite is named by its whole path`() {
        val deserializer = ResultMapper(
            dummyRegistry.catalog,
            listOf(ReflectionCompositeConverter, CollectionArrayConverter),
            TypeManager(dummyRegistry).lookup
        )

        // create invalid legionary (name is null but expected String)
        val nameless = createComposite(
            mapOf(
                "name" to null,
                "age" to 20,
                "castra" to createComposite(mapOf("river" to "Rhenus", "province" to "Germania Superior"))
            )
        )

        val array = createArray(listOf(nameless))
        val legionComposite = createComposite(mapOf("name" to "Legio XIV Gemina", "legionaries" to array))

        val ex = assertFailsWith<MappingException> {
            deserializer.deserialize<Legion>(legionComposite, typeOf<Legion>(), legionComposite.type)
        }
        logger.error(ex) {}
        assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, ex.reason)
        assertEquals(listOf("legionaries", "[0]", "name"), ex.path.asReversed(), "Expected path missing, got: ${ex.path}")
    }

    @Test
    fun `a NULL element of a list that holds none is named by its index`() {
        val deserializer = ResultMapper(
            dummyRegistry.catalog,
            listOf(ReflectionCompositeConverter, CollectionArrayConverter),
            TypeManager(dummyRegistry).lookup
        )

        // legionaries is List<Legionary> (non-nullable elements)
        // we put null as one of the elements
        val array = createArray(listOf(null))
        val legionComposite = createComposite(mapOf("name" to "Legio XIV Gemina", "legionaries" to array))

        val ex = assertFailsWith<MappingException> {
            deserializer.deserialize<Legion>(legionComposite, typeOf<Legion>(), legionComposite.type)
        }
        logger.error(ex) {}
        val details = ex.getDetailedMessage()
        assertEquals(listOf("legionaries", "[0]"), ex.path.asReversed(), "Expected path missing, got: ${ex.path}")
        assertTrue(details.contains("Null array element for non-nullable type"), "Expected null element message, got: $details")
    }

    // --- Where a container's own accessor is the leaf ------------------------------------------------

    @Test
    fun `a composite accessor names the attribute it failed on`() {
        // Read out of a container by hand - which is what a hand-written converter does - and the path has to
        // end somewhere. Without this it ends at the attribute above, and says nothing about which attribute
        // of it was being read.
        val composite = createComposite(mapOf("street" to "Via Sacra", "city" to "Roma"))

        val ex = assertFailsWith<MappingException> { composite.get<Int>("city") }

        assertEquals(listOf("city"), ex.path)
        assertEquals(MappingExceptionReason.CONVERSION_ERROR, ex.reason)
    }

    @Test
    fun `an array accessor names the element position`() {
        val array = createArray(listOf("Roma", "Ostia"))

        val ex = assertFailsWith<MappingException> { array.get<Int>(1) }

        assertEquals(listOf("[1]"), ex.path)
    }

    @Test
    fun `a lookup that finds nothing gets no path`() {
        // The rule the two above are one half of: a path says where the value was, so there is none to give
        // for a position that holds nothing. The index is in the message, and saying it twice would read as
        // though something had been found there.
        val composite = createComposite(mapOf("street" to "Via Sacra"))

        val outOfBounds = assertFailsWith<MappingException> { composite.get<String>(9) }
        assertEquals(emptyList(), outOfBounds.path)
        assertEquals(MappingExceptionReason.COLUMN_NOT_FOUND, outOfBounds.reason)

        val noSuchName = assertFailsWith<MappingException> { composite.get<String>("forum") }
        assertEquals(emptyList(), noSuchName.path)
        assertEquals(MappingExceptionReason.COLUMN_NOT_FOUND, noSuchName.reason)
    }
}
