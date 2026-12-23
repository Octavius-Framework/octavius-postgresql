package io.github.octaviusframework.driver.converter.array

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.driver.type.PgStandardType
import io.github.octaviusframework.driver.type.range.rangeOf
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.driver.util.reflection.toDataMap
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

/**
 * Every dimension of a PostgreSQL array is its own level on the Kotlin side, and each level can be any shape the
 * driver maps an array to - a collection, an `Array<T>` or a primitive array - in both directions.
 */
class NestedArrayTest : AbstractIntegrationTest() {

    enum class Allegiance { Loyal, Rebel }
    data class Domicile(val street: String, val city: String)

    /** The database's `rank` has a `TRIBUNUS` this does not, which the enum converter refuses. */
    enum class Rank { Legatus }

    private lateinit var session: OctaviusSession

    override val schema = """
        CREATE TYPE allegiance AS ENUM ('LOYAL', 'REBEL');
        CREATE TYPE domicile AS (street text, city text);
        CREATE TYPE rank AS ENUM ('LEGATUS', 'TRIBUNUS');
    """.trimIndent()

    @BeforeAll
    fun setup() {
        session = openSession()
        session.typeManager.registerEnum<Allegiance>("allegiance")
        session.typeManager.registerAutoComposite<Domicile>("domicile")
        session.typeManager.registerEnum<Rank>("rank")
    }

    @AfterAll
    fun teardown() {
        session.close()
    }

    private inline fun <reified T> read(sql: String): T = session.createNativeQuery(sql).fetchRowStrict().get(0)

    private inline fun <reified T> roundTrip(value: Any): T =
        session.createNativeQuery("SELECT $1").fetchRowStrict(value).get(0)

    private fun declaredType(value: Any): String =
        session.createNativeQuery("SELECT pg_typeof($1)::text").fetchRowStrict(value).get(0)

    @Test
    fun `a two-dimensional array reads as a list of primitive arrays`() {
        val cohorts: List<IntArray> = read("SELECT ARRAY[[1, 2, 3], [4, 5, 6]]")

        assertEquals(2, cohorts.size)
        assertArrayEquals(intArrayOf(1, 2, 3), cohorts[0])
        assertArrayEquals(intArrayOf(4, 5, 6), cohorts[1])
    }

    @Test
    fun `a three-dimensional array reads as a list of arrays of primitive arrays`() {
        val legions: List<Array<IntArray>> = read("SELECT ARRAY[[[1, 2], [3, 4]], [[5, 6], [7, 8]]]")

        assertEquals(2, legions.size)
        assertEquals(2, legions[1].size)
        assertArrayEquals(intArrayOf(7, 8), legions[1][1])
    }

    @Test
    fun `an array reads as Array of T, nulls and enums included`() {
        assertArrayEquals(arrayOf("Capua", "Ariminum"), read<Array<String>>("SELECT ARRAY['Capua', 'Ariminum']"))
        assertArrayEquals(arrayOf(1, null, 3), read<Array<Int?>>("SELECT ARRAY[1, NULL, 3]"))
        assertArrayEquals(
            arrayOf(Allegiance.Rebel, Allegiance.Loyal),
            read<Array<Allegiance>>("SELECT ARRAY['REBEL', 'LOYAL']::allegiance[]")
        )
        assertEquals(0, read<Array<String>>("SELECT '{}'::text[]").size)
    }

    @Test
    fun `an array reads as any collection type an ArrayList or a LinkedHashSet fits`() {
        assertEquals(arrayListOf(1, 2, 2), read<ArrayList<Int>>("SELECT ARRAY[1, 2, 2]"))
        assertEquals(hashSetOf(1, 2), read<HashSet<Int>>("SELECT ARRAY[1, 2, 2]"))
        assertEquals(linkedSetOf(1, 2), read<LinkedHashSet<Int>>("SELECT ARRAY[1, 2, 2]"))
        assertEquals(hashSetOf(1), read<HashSet<Int>>("SELECT ARRAY[1]"))
        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), read<ArrayList<ArrayList<Int>>>("SELECT ARRAY[[1, 2], [3, 4]]"))
    }

    @Test
    fun `a collection type that has to be built its own way is not claimed`() {
        val ex = assertThrows<MappingException> { read<java.util.LinkedList<Int>>("SELECT ARRAY[1, 2]") }

        assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, ex.reason)
    }

    @Test
    fun `an Array of lists takes the inner dimension as lists`() {
        val grid: Array<List<Int>> = read("SELECT ARRAY[[1, 2], [3, 4]]")

        assertEquals(listOf(listOf(1, 2), listOf(3, 4)), grid.toList())
    }

    @Test
    fun `a Kotlin type with fewer levels than the array fails with the index in the path`() {
        val ex = assertThrows<MappingException> { read<List<Int>>("SELECT ARRAY[[1, 2], [3, 4]]") }

        assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, ex.reason)
        assertTrue(ex.path.contains("[0]"), "expected '[0]' in path, got ${ex.path}")
    }

    @Test
    fun `a primitive array refuses an array of more than one dimension`() {
        val ex = assertThrows<MappingException> { read<IntArray>("SELECT ARRAY[[1, 2], [3, 4]]") }

        assertEquals(MappingExceptionReason.CONVERSION_ERROR, ex.reason)
    }

    @Test
    fun `a NULL element fails a primitive array with its index, as it fails a List of Int`() {
        val ex = assertThrows<MappingException> { read<IntArray>("SELECT ARRAY[1, NULL, 3]") }

        assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, ex.reason)
        assertTrue(ex.path.contains("[1]"), "expected '[1]' in path, got ${ex.path}")
    }

    @Test
    fun `an element its converter fails on is named by its index, whatever the converter threw`() {
        fun refused(sql: String, read: (String) -> Unit): MappingException {
            val ex = assertThrows<MappingException> { read(sql) }
            assertEquals(MappingExceptionReason.CONVERSION_ERROR, ex.reason)
            return ex
        }

        val list = refused("SELECT ARRAY['LEGATUS', 'TRIBUNUS']::rank[] AS ranks") { read<List<Rank>>(it) }
        val array = refused("SELECT ARRAY['LEGATUS', 'TRIBUNUS']::rank[] AS ranks") { read<Array<Rank>>(it) }
        val nested = refused("SELECT ARRAY[['LEGATUS'], ['TRIBUNUS']]::rank[] AS ranks") { read<List<List<Rank>>>(it) }

        assertEquals(listOf("ranks", "[1]"), list.path.asReversed())
        assertEquals(listOf("ranks", "[1]"), array.path.asReversed())
        assertEquals(listOf("ranks", "[1]", "[0]"), nested.path.asReversed())
        assertTrue(list.cause is IllegalArgumentException, "the converter's own exception is the cause, got ${list.cause}")
    }

    @Test
    fun `primitive arrays nested in a list or an Array are written as a dimension`() {
        val pairs = listOf(intArrayOf(1, 2), intArrayOf(3, 4))
        assertEquals("integer[]", declaredType(pairs))
        assertEquals("{{1,2},{3,4}}", session.createNativeQuery("SELECT $1::text").fetchRowStrict(pairs).get<String>(0))

        val back: Array<IntArray> = roundTrip(arrayOf(intArrayOf(1, 2), intArrayOf(3, 4)))
        assertArrayEquals(intArrayOf(3, 4), back[1])
    }

    @Test
    fun `ragged nesting is refused with the position of the first level out of shape`() {
        fun refused(value: Any): MappingException {
            val ex = assertThrows<MappingException> { declaredType(value) }
            assertEquals(MappingExceptionReason.CONVERSION_ERROR, ex.reason)
            return ex
        }

        // The total matches the 3 x 2 the first entries suggest, so only a check per level catches it
        assertEquals(listOf("[1]"), refused(listOf(listOf(1, 2), listOf(3, 4, 5), listOf(6))).path.take(1))
        assertEquals(listOf("[1]"), refused(listOf(intArrayOf(1, 2), null)).path.take(1))
        assertEquals(listOf("[1]"), refused(listOf(1, listOf(2))).path.take(1))
        assertEquals(listOf("[1]", "[0]"), refused(listOf(listOf(listOf(1), listOf(2, 3)))).path.take(2))
    }

    @Test
    fun `a ByteArray inside a list stays a bytea element`() {
        assertEquals("bytea[]", declaredType(listOf(byteArrayOf(1, 2), byteArrayOf(3))))
    }

    @Test
    fun `an Array with no non-null element takes its type from the element class`() {
        assertEquals("text[]", declaredType(emptyArray<String>()))
        assertEquals("integer[]", declaredType(emptyArray<Int>()))
        assertEquals("allegiance[]", declaredType(emptyArray<Allegiance>()))
        assertEquals("allegiance[]", declaredType(arrayOfNulls<Allegiance>(2)))
        assertEquals("domicile[]", declaredType(emptyArray<Domicile>()))
        assertEquals("integer[]", declaredType(emptyArray<IntArray>()))

        val none: Array<Allegiance?> = roundTrip(arrayOfNulls<Allegiance>(2))
        assertArrayEquals(arrayOf<Allegiance?>(null, null), none)
    }

    data class Legatus(
        val allegiances: List<Allegiance>,
        val domiciles: Set<Domicile>,
        val epithets: List<String?>,
        val cohorts: List<IntArray>,
        val seals: List<ByteArray>,
        val edicts: List<JsonArray>,
        val campaigns: List<List<Allegiance>>
    )

    @Test
    fun `a collection from toDataMap takes its type from the element class its property declares`() {
        val map = Legatus(
            allegiances = emptyList(),
            domiciles = emptySet(),
            epithets = listOf(null, null),
            cohorts = emptyList(),
            seals = emptyList(),
            edicts = emptyList(),
            campaigns = listOf(emptyList())
        ).toDataMap()

        assertEquals("allegiance[]", declaredType(map.getValue("allegiances")!!))
        assertEquals("domicile[]", declaredType(map.getValue("domiciles")!!))
        assertEquals("text[]", declaredType(map.getValue("epithets")!!))
        assertEquals("integer[]", declaredType(map.getValue("cohorts")!!))
        assertEquals("bytea[]", declaredType(map.getValue("seals")!!))
        assertEquals("jsonb[]", declaredType(map.getValue("edicts")!!))
        assertEquals("allegiance[]", declaredType(map.getValue("campaigns")!!))

        val none: List<Allegiance> = roundTrip(map.getValue("campaigns")!!)
        assertEquals(emptyList<Allegiance>(), none)
    }

    @Test
    fun `a collection, an Array or a primitive array sent as a type of another kind is refused as not an array`() {
        for (value in listOf(listOf(1, 2), arrayOf(1, 2), intArrayOf(1, 2))) {
            val ex = assertThrows<TypeException> { declaredType(value.withPgType(PgStandardType.INT4)) }
            assertEquals(TypeExceptionReason.NOT_A_CONTAINER, ex.reason, value::class.simpleName)
            assertEquals("Type 'int4' is not an array", ex.details)
        }
    }

    @Test
    fun `an empty list still has no element type to go by`() {
        val ex = assertThrows<TypeException> { declaredType(emptyList<String>()) }

        assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, ex.reason)
    }

    @Test
    fun `an element refused as not the container it is declared as is named by its position`() {
        val terms = listOf(rangeOf(1, 5), rangeOf(6, 9)).withPgType(PgStandardType.INT4_ARRAY)

        val ex = assertThrows<TypeException> { declaredType(terms) }

        assertEquals(TypeExceptionReason.NOT_A_CONTAINER, ex.reason)
        assertEquals(listOf("\$1", "[0]"), ex.path.asReversed())
    }
}
