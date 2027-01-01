package io.github.octaviusframework.driver.converter

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** A row, a composite or a `ROW(...)` read as a map holds a `NULL` only where the map's value type takes one. */
class MapValueNullabilityTest : AbstractIntegrationTest() {

    override val schema = "CREATE TYPE census_entry AS (cognomen text, iugera int4)"

    private fun row() =
        openSession().use { it.createNativeQuery("SELECT 7 AS legio, NULL::int4 AS cohors").fetchRowStrict() }

    private inline fun <reified T> read(sql: String): T =
        openSession().use { it.createNativeQuery(sql).fetchFieldStrict<T>() }

    private inline fun <reified T> refused(sql: String): MappingException =
        assertFailsWith<MappingException> { read<T>(sql) }

    @Test
    fun `a NULL is refused in a map of non-nullable values, named by its path`() {
        val row = assertFailsWith<MappingException> { row().toObject<Map<String, Int>>() }
        assertEquals(listOf("cohors"), row.path)

        val composite = refused<Map<String, Any>>("SELECT ROW('Cicero', NULL)::census_entry AS entry")
        assertEquals(listOf("entry", "iugera"), composite.path.asReversed())

        val record = refused<Map<String, String>>("SELECT ROW('status', 'active', 'province', NULL::text) AS r")
        assertEquals(listOf("r", "province"), record.path.asReversed())

        for (e in listOf(row, composite, record)) assertEquals(MappingExceptionReason.REQUIRED_ATTRIBUTE_MISSING, e.reason)
    }

    @Test
    fun `a NULL is a null entry in a map of nullable values`() {
        assertEquals(mapOf("legio" to 7, "cohors" to null), row().toObject<Map<String, Int?>>())
        assertEquals(
            mapOf("cognomen" to "Cicero", "iugera" to null),
            read<Map<String, Any?>>("SELECT ROW('Cicero', NULL)::census_entry AS entry")
        )
        assertEquals(mapOf("province" to null), read<Map<String, Any?>>("SELECT ROW('province', NULL::text)"))
    }
}
