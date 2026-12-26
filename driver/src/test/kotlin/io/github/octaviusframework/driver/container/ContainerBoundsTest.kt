package io.github.octaviusframework.driver.container

import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.exception.MappingExceptionReason
import io.github.octaviusframework.driver.type.PgType
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertAll
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** A position outside a container is a mapping failure like any other, not an `IndexOutOfBoundsException`. */
class ContainerBoundsTest {

    private val compositeType = PgType.Composite(
        oid = 1,
        name = "residence",
        schema = "public",
        attributes = linkedMapOf("city" to 25, "street" to 25)
    )

    private fun composite() = PgComposite(compositeType, arrayOf<Any?>("Roma", "Via Sacra"))

    private fun array() = PgArray(
        arrayOid = 1007,
        elementOid = 23,
        dimensions = listOf(ArrayDimension(2, 1)),
        elements = listOf(10, 20)
    )

    private fun record() = PgRecord(PgType.Record, intArrayOf(23, 25), arrayOf<Any?>(7, "denarii"))

    private fun multirange() = PgMultirange.create(
        multirangeOid = 4451,
        rangeOid = 3904,
        ranges = listOf(PgRange.create(3904, 23, 1, 10))
    )

    @Test
    fun `a position outside is COLUMN_NOT_FOUND, whichever accessor it is given to`() {
        val accessors = mapOf<String, (Int) -> Unit>(
            "array get" to { array().get<Int>(it) },
            "composite get" to { composite().get<String>(it) },
            "composite set" to { composite()[it] = "Ostia" },
            "composite getAttributeOid" to { composite().getAttributeOid(it) },
            "record get" to { record().get<String>(it) },
            "record getAttributeOid" to { record().getAttributeOid(it) },
            "multirange get" to { multirange()[it] }
        )
        assertAll(accessors.flatMap { (accessor, use) ->
            listOf(-1, 2).map { position ->
                {
                    val exception = assertFailsWith<MappingException>("$accessor at $position") { use(position) }
                    assertEquals(MappingExceptionReason.COLUMN_NOT_FOUND, exception.reason, accessor)
                    assertTrue(exception.details.contains("out of bounds"), exception.details)
                }
            }
        })
    }

    @Test
    fun `the message names the position, the container and how many attributes it has`() {
        val details = assertFailsWith<MappingException> { composite().get<String>(7) }.details
        assertTrue(listOf("7", "residence", "2 attributes").all { it in details }, details)
    }

    @Test
    fun `a position that is there still answers with the value`() {
        assertEquals(20, array().get<Int>(1))
        assertEquals("Via Sacra", composite().get<String>(1))
        assertEquals(25, composite().getAttributeOid(1))
        assertEquals("Ostia", composite().apply { this[0] = "Ostia" }.get<String>(0))
        assertEquals("denarii", record().get<String>(1))
        assertEquals(25, record().getAttributeOid(1))
        assertEquals(1, multirange()[0].lowerBound<Int>())
    }
}
