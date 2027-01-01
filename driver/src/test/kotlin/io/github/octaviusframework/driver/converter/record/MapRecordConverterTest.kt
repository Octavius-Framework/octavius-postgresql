package io.github.octaviusframework.driver.converter.record

import io.github.octaviusframework.driver.converter.result.record.MapRecordConverter
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs

/**
 * Covers [MapRecordConverter]: an anonymous `ROW(...)` of keys and values read as a map, with both halves of each
 * pair going through the converter chain against the `Map` type arguments asked for.
 *
 * Which type a key is converted against is the OID PostgreSQL sends for its field: a bare literal in
 * `ROW(1, 'primus')` arrives as `int4` and `text`, which is what lets a key type be named for it at all.
 */
class MapRecordConverterTest : AbstractIntegrationTest() {

    data class Tribute(val amount: Int, val currency: String)

    override val schema = "CREATE TYPE tribute AS (amount int, currency text)"

    @BeforeAll
    fun register() {
        openSession().use { it.typeManager.registerAutoComposite<Tribute>("tribute") }
    }

    private inline fun <reified T> read(row: String): T =
        openSession().use { it.createNativeQuery("SELECT $row AS r").fetchFieldStrict<T>() }

    private inline fun <reified T> refused(row: String): MappingException =
        assertFailsWith<MappingException> { read<T>(row) }

    //----------------------------------------WHAT THE KEY IS CONVERTED AGAINST-----------------------------------------

    @Test
    fun `a key is text, an Int or a registered class as the map asks, the class under Any too`() {
        assertEquals(
            mapOf<String, Any?>("status" to "active", "province" to 7),
            read<Map<String, Any?>>("ROW('status', 'active', 'province', 7)")
        )
        assertEquals(mapOf(1 to "primus", 2 to "secundus"), read<Map<Int, String>>("ROW(1, 'primus', 2, 'secundus')"))

        // The point of naming a data class for it: the key is reachable by equality rather than by identity,
        // which a raw container would be.
        val denarii = Tribute(40, "denarius")
        assertEquals(7, read<Map<Tribute, Int>>("ROW(ROW(40, 'denarius')::tribute, 7)")[denarii])
        assertEquals(7, read<Map<Any, Any?>>("ROW(ROW(40, 'denarius')::tribute, 7)")[denarii])
    }

    @Test
    fun `asked as Any each half is what the converter chain makes of it`() {
        val mapped = read<Any>("ROW(1, 'primus')") as Map<*, *>

        assertEquals(mapOf(1 to "primus"), mapped)
        assertIs<Int>(mapped.keys.single())
    }

    @Test
    fun `keys of different types stay different keys`() {
        // An int4 1 and a text '1' are two keys in SQL, so they are two in the map as well.
        val mapped = read<Map<Any, Any?>>("ROW(1, 'by number', '1'::text, 'by name')")

        assertEquals(2, mapped.size)
        assertEquals("by number", mapped[1])
        assertEquals("by name", mapped["1"])
    }

    @Test
    fun `a key that converts to none of what was asked for fails where it is met`() {
        val e = refused<Map<String, Any?>>("ROW(1, 'primus')")

        assertEquals(MappingExceptionReason.NO_CONVERTER_FOUND, e.reason)
        // The position is what names a record's fields, there being no names on the wire to use.
        assertEquals(listOf("r", "[0]"), e.path.asReversed())
    }

    //--------------------------------------------WHAT THE VALUES GO THROUGH--------------------------------------------

    @Test
    fun `values go through the full chain, nested records included`() {
        val mapped = read<Map<String, Any?>>(
            "ROW('payload', ROW(40, 'denarius')::tribute, 'inner', ROW('depth', 2))"
        )

        assertEquals(Tribute(40, "denarius"), mapped["payload"])
        assertEquals(mapOf("depth" to 2), mapped["inner"])
    }

    //------------------------------------------------THE THREE REFUSALS------------------------------------------------

    @Test
    fun `an odd number of fields, a NULL key and a key met twice are refused, the key at its position`() {
        val odd = refused<Map<String, Any?>>("ROW('status', 'active', 'orphan')")
        val nullKey = refused<Map<String, Any?>>("ROW(NULL::text, 'active')")
        val duplicate = refused<Map<String, Any?>>("ROW('status', 'active', 'status', 'pending')")

        for (e in listOf(odd, nullKey, duplicate)) assertEquals(MappingExceptionReason.CONVERSION_ERROR, e.reason)
        assertEquals(listOf("r", "[0]"), nullKey.path.asReversed())
        // The second key is the one at fault, not the first.
        assertEquals(listOf("r", "[2]"), duplicate.path.asReversed())
    }
}
