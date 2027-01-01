package io.github.octaviusframework.migrations

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MigrationVersionTest {

    private fun version(text: String) = MigrationVersion.parse(text)

    // ---------------------------------------------------------------- ordering

    @Test
    fun `orders by number, not by text, up to a timestamp`() {
        val ascending = listOf("0", "1", "1.0.1", "1.1", "1.9", "1.10", "1.99", "2", "20260827120000", "20260827120001")
        assertEquals(ascending, ascending.reversed().map(::version).sorted().map { it.text })
    }

    // ---------------------------------------------------------------- identity

    @Test
    fun `trailing zeroes and an underscore for a dot do not make a different version`() {
        for ((one, other) in listOf("1" to "1.0.0", "0" to "0.0", "1.2.3" to "1_2_3")) {
            assertEquals(version(one), version(other))
            assertEquals(version(one).hashCode(), version(other).hashCode())
        }
        assertNotEquals(version("1.0.1"), version("1.1"))
    }

    @Test
    fun `the canonical spelling writes underscores as dots and keeps trailing zeroes`() {
        // A class name cannot hold a dot, and that grammar has no business reaching a column people query.
        val fromClass = version("2_1")
        assertEquals("2_1", fromClass.text)
        assertEquals("2.1", fromClass.canonical)
        assertEquals("2.1", fromClass.toString())

        // Collapsing 1.0 to 1 would print one odd row among 1.0, 1.1, 1.2.
        assertEquals("1.0", version("1.0").canonical)
    }

    // ---------------------------------------------------------------- refusals

    @Test
    fun `a part that is not a number, is signed, empty or too large is refused, naming it`() {
        for (text in listOf("", "-1", "1.-2", "1..2", "1.", ".1", "99999999999999999999")) {
            assertThrows<MigrationException>(text) { version(text) }
        }

        val e = assertThrows<MigrationException> { version("1.x.2") }
        assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
        assertTrue(e.details!!.contains("\"x\""), "the refusal should name the part it choked on: ${e.details}")
    }

    @Test
    fun `a configured version that is not one is the configuration's fault, and says which property`() {
        val e = assertThrows<MigrationException> { MigratorConfig(target = "1.x") }

        assertEquals(MigrationExceptionReason.CONFIGURATION, e.reason)
        assertTrue(e.details!!.startsWith("target: "), "should name the property: ${e.details}")
    }
}
