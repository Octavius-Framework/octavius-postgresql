package io.github.octaviusframework.driver.converter.range

import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.type.range.multiRangeOf
import io.github.octaviusframework.driver.type.range.rangeOf
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Which range type an unnamed range goes out as, where its subtype has more than one. */
class RangeTypeChoiceTest : AbstractIntegrationTest() {

    override val schema = """
        CREATE TYPE tenure_range AS RANGE (subtype = int4);
        CREATE TYPE nomen_range AS RANGE (subtype = text);
        CREATE TYPE cognomen_range AS RANGE (subtype = text, collation = "C");
    """.trimIndent()

    private fun typeSentFor(param: Any): String = openSession().use { session ->
        session.createNativeQuery("SELECT pg_typeof($1)::text").fetchFieldStrict<String>(param)
    }

    @Test
    fun `a custom range type over int4 leaves an unnamed range to int4range`() {
        assertEquals("int4range", typeSentFor(rangeOf(5, 15)))
        assertEquals("int4multirange", typeSentFor(multiRangeOf(rangeOf(5, 15))))
    }

    @Test
    fun `a custom range type goes out where it is named`() {
        assertEquals("tenure_range", typeSentFor(rangeOf(5, 15).withPgType("tenure_range")))
        assertEquals("tenure_multirange", typeSentFor(multiRangeOf(rangeOf(5, 15)).withPgType("tenure_multirange")))
        assertEquals("cognomen_range", typeSentFor(rangeOf("Caesar", "Cicero").withPgType("cognomen_range")))
    }

    @Test
    fun `two custom range types over one subtype refuse an unnamed range, naming both`() {
        for (param in listOf(rangeOf("Caesar", "Cicero"), multiRangeOf(rangeOf("Caesar", "Cicero")))) {
            val refused = assertFailsWith<TypeException> { typeSentFor(param) }

            assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, refused.reason)
            assertContains(refused.details!!, "'public.nomen_range', 'public.cognomen_range'")
        }
    }
}
