package io.github.octaviusframework.driver.type

import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.InvalidOperationExceptionReason
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class PgBitsTest : AbstractIntegrationTest() {

    override val schema = "CREATE TABLE vigiliae (excubiae bit(8), signa varbit)"

    @Test
    fun `a bit string keeps its length and its order, zeros at the end included`() {
        openSession().use { session ->
            for (text in listOf("", "0", "1", "0000000", "10000000", "00000001", "100000000", "01101000000000000")) {
                val bits = PgBits.parse(text)
                for (type in listOf("bit", "varbit")) {
                    val row = session.createNativeQuery("SELECT $1 AS bits, $1::text AS written")
                        .fetchRowStrict(bits.withPgType(type))
                    assertEquals(text, row.get<String>("written"), "$type '$text'")
                    assertEquals(bits, row.get<PgBits>("bits"), "$type '$text'")
                }
            }
        }
    }

    @Test
    fun `a bit string goes into a bit and a varbit column with no type stated`() {
        openSession().use { session ->
            val firstWatch = PgBits(8) { it == 0 }
            val row = session.createNativeQuery("INSERT INTO vigiliae VALUES ($1, $2) RETURNING excubiae, signa")
                .fetchRowStrict(firstWatch, PgBits.parse("100"))

            assertEquals(firstWatch, row.get<PgBits>("excubiae"))
            assertEquals("100", row.get<PgBits>("signa").toString())
        }
    }

    @Test
    fun `bits are read by index, and equal only at the same length`() {
        val bits = PgBits.parse("100000001")

        assertEquals(listOf(0, 8), (0 until bits.size).filter { bits[it] })
        assertEquals(PgBits(9) { it % 8 == 0 }, bits)
        assertEquals(PgBits(9) { it % 8 == 0 }.hashCode(), bits.hashCode())
        assertNotEquals(PgBits.parse("1"), PgBits.parse("10"))
    }

    @Test
    fun `an index outside the string, a negative size and a character that is not a bit are refused`() {
        val refused = listOf<() -> Any>(
            { PgBits.parse("101")[3] }, { PgBits.parse("101")[-1] }, { PgBits(-1) { true } }, { PgBits.parse("102") }
        )
        for (call in refused) {
            assertEquals(InvalidOperationExceptionReason.INVALID_ARGUMENT, assertThrows<InvalidOperationException> { call() }.reason)
        }
    }
}
