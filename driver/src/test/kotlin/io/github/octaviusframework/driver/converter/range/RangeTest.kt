package io.github.octaviusframework.driver.converter.range

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.type.PgStandardType
import io.github.octaviusframework.driver.type.range.MultiRange
import io.github.octaviusframework.driver.type.range.Range
import io.github.octaviusframework.driver.type.range.multiRangeOf
import io.github.octaviusframework.driver.type.range.rangeOf
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RangeTest : AbstractIntegrationTest() {

    data class Milestone(val road: Int, val mile: Int)

    /** A data class with no type registered for it. */
    data class Watchtower(val road: Int, val mile: Int)

    override val schema = """
        CREATE TYPE milestone AS (road int, mile int);
        CREATE TYPE road_stretch AS RANGE (subtype = milestone);
        CREATE TYPE tenure_range AS RANGE (subtype = int4);
        CREATE TYPE nomen_range AS RANGE (subtype = text);
        CREATE TYPE cognomen_range AS RANGE (subtype = text, collation = "C");
    """.trimIndent()

    @BeforeAll
    fun register() {
        openSession().use { it.typeManager.registerAutoComposite<Milestone>("milestone") }
    }

    //----------------------------------------------------ROUND TRIP----------------------------------------------------

    @Test
    fun `a range and a multirange go out and read back as PostgreSQL normalizes them`() {
        openSession().use { session ->
            fun range(sent: Range<Int>) = session.createNativeQuery("SELECT $1::int4range").fetchFieldStrict<Range<Int>>(sent)

            assertEquals(rangeOf(5, 16), range(rangeOf(5, 15, isLowerInclusive = true, isUpperInclusive = true)))
            assertEquals(rangeOf(upperBound = 10), range(rangeOf(upperBound = 10)))

            val leaves = multiRangeOf(rangeOf(1, 5), rangeOf(lowerBound = 10, upperBound = null, isLowerInclusive = false))
            assertEquals(
                multiRangeOf(rangeOf(1, 5), rangeOf(lowerBound = 11)),
                session.createNativeQuery("SELECT $1::int4multirange").fetchFieldStrict<MultiRange<Int>>(leaves)
            )
        }
    }

    @Test
    fun `a range written in SQL reads with its bounds and which of them it includes`() {
        openSession().use { session ->
            val multirange = session.createNativeQuery("SELECT '{[1,5], [10,20)}'::int4multirange")
                .fetchFieldStrict<MultiRange<Int>>()
            assertEquals(listOf(1 to 6, 10 to 20), multirange.ranges.map { it.lowerBound to it.upperBound })
            assertTrue(multirange.ranges.all { it.isLowerInclusive && !it.isUpperInclusive })
        }
    }

    @Test
    fun `a range and a multirange over a composite go out and read back`() {
        openSession().use { session ->
            val first = rangeOf(Milestone(1, 10), Milestone(1, 20))
            val stretches = multiRangeOf(first, rangeOf(Milestone(1, 30), Milestone(1, 40)))

            assertEquals(first, session.createNativeQuery("SELECT $1").fetchFieldStrict<Range<Milestone>>(first))
            assertEquals(stretches, session.createNativeQuery("SELECT $1").fetchFieldStrict<MultiRange<Milestone>>(stretches))
        }
    }

    //---------------------------------------------THE TYPE IT GOES OUT AS----------------------------------------------

    private fun typeSentFor(param: Any): String = openSession().use { session ->
        session.createNativeQuery("SELECT pg_typeof($1)::text").fetchFieldStrict<String>(param)
    }

    @Test
    fun `a range goes out as the built-in type over its subtype, and as another where it is named`() {
        assertEquals("int4range", typeSentFor(rangeOf(5, 15)))
        assertEquals("int4multirange", typeSentFor(multiRangeOf(rangeOf(5, 15))))

        assertEquals("tenure_range", typeSentFor(rangeOf(5, 15).withPgType("tenure_range")))
        assertEquals("tenure_multirange", typeSentFor(multiRangeOf(rangeOf(5, 15)).withPgType("tenure_multirange")))
        assertEquals("cognomen_range", typeSentFor(rangeOf("Caesar", "Cicero").withPgType("cognomen_range")))
    }

    @Test
    fun `two custom range types over one subtype refuse an unnamed range, naming both`() {
        for (param in listOf(rangeOf("Caesar", "Cicero"), multiRangeOf(rangeOf("Caesar", "Cicero")))) {
            val refused = typeExceptionFor(param)
            assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, refused.reason)
            assertContains(refused.details!!, "'public.nomen_range', 'public.cognomen_range'")
        }
    }

    private fun typeExceptionFor(param: Any): TypeException = openSession().use { session ->
        assertFailsWith<TypeException> { session.createNativeQuery("SELECT $1").fetchRowStrict(param) }
    }

    @Test
    fun `a Range or MultiRange sent as a type of another kind is refused as not that container`() {
        val asInt = typeExceptionFor(rangeOf(1, 5).withPgType(PgStandardType.INT4))
        assertEquals(TypeExceptionReason.NOT_A_CONTAINER, asInt.reason)
        assertEquals("Type 'int4' is not a range", asInt.details)

        val asRange = typeExceptionFor(multiRangeOf(rangeOf(1, 5)).withPgType("int4range"))
        assertEquals(TypeExceptionReason.NOT_A_CONTAINER, asRange.reason)
        assertEquals("Type 'int4range' is not a multirange", asRange.details)
    }

    @Test
    fun `a Range or MultiRange over a class with no PostgreSQL type is refused naming the class`() {
        val watchtower = Watchtower::class.qualifiedName!!

        val range = typeExceptionFor(rangeOf(Watchtower(1, 10), Watchtower(1, 20)))
        assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, range.reason)
        assertContains(range.details!!, "range bounds of $watchtower")

        val multirange = typeExceptionFor(MultiRange.empty<Watchtower>())
        assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, multirange.reason)
        assertContains(multirange.details!!, "multirange bounds of $watchtower")
    }

    private fun refusedParameter(param: Any): MappingException = openSession().use { session ->
        assertFailsWith<MappingException> { session.createNativeQuery("SELECT $1").fetchRowStrict(param) }
    }

    //--------------------------------------------WHERE A BOUND IS AT FAULT---------------------------------------------

    @Test
    fun `a bound that cannot be sent is named by its side, and in a multirange by its range too`() {
        val refused = mapOf(
            rangeOf("V", "X").withPgType("int4range") to listOf("\$1", "lower"),
            rangeOf<String>(upperBound = "X").withPgType("int4range") to listOf("\$1", "upper"),
            multiRangeOf(rangeOf<String>(upperBound = "III"), rangeOf("V", "X")).withPgType("int4multirange")
                to listOf("\$1", "[0]", "upper")
        )
        for ((param, path) in refused) {
            val e = refusedParameter(param)
            assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, e.reason)
            assertEquals(path, e.path.asReversed())
        }
    }

    private inline fun <reified T> refusedColumn(sql: String): MappingException = openSession().use { session ->
        assertFailsWith<MappingException> { session.createNativeQuery(sql).fetchFieldStrict<T>() }
    }

    @Test
    fun `a bound that cannot be read is named by its side, and in a multirange by its range too`() {
        val refused = mapOf(
            refusedColumn<Range<String>>("SELECT '[1,5)'::int4range AS term") to listOf("term", "lower"),
            refusedColumn<Range<String>>("SELECT '(,5)'::int4range AS term") to listOf("term", "upper"),
            refusedColumn<MultiRange<String>>("SELECT '{(,3), [7,9)}'::int4multirange AS terms")
                to listOf("terms", "[0]", "upper")
        )
        for ((e, path) in refused) {
            assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, e.reason)
            assertEquals(path, e.path.asReversed())
        }
    }
}
