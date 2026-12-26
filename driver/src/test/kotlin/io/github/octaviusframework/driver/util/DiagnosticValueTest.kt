package io.github.octaviusframework.driver.util

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticValueTest {

    private data class Dto(val id: Int, val name: String)

    @Test
    fun `renders a small value whole, walking arrays and maps, and a ByteArray by its size`() {
        val rendered = mapOf(
            null to "null",
            42 to "42",
            "Marcus" to "Marcus",
            Dto(1, "Cicero") to "Dto(id=1, name=Cicero)",
            intArrayOf(1, 2, 3) to "[1, 2, 3]",
            booleanArrayOf(true, false) to "[true, false]",
            arrayOf("a", "b") to "[a, b]",
            linkedMapOf("a" to 1, "b" to 2) to "[a=1, b=2]",
            ByteArray(4_000_000) to "ByteArray(4000000 bytes)",
            listOf(ByteArray(8)) to "[ByteArray(8 bytes)]"
        )
        for ((value, expected) in rendered) assertEquals(expected, formatDiagnosticValue(value))
    }

    /**
     * A bulk write passes one array per column, so a ten-thousand element parameter is the documented idiom rather
     * than an abuse, and rendering it whole before trimming would build megabytes on the error path.
     */
    @Test
    fun `bounds a large value by its length, its elements and its depth`() {
        val long = formatDiagnosticValue("x".repeat(10_000))
        assertEquals(DIAGNOSTIC_VALUE_MAX_LENGTH + 3, long.length)
        assertTrue(long.endsWith("..."))

        assertEquals("[0, 1, 2, 3, 4, 5, 6, 7, 8, 9, ... +9990 more]", formatDiagnosticValue((0 until 10_000).toList()))
        assertTrue(formatDiagnosticValue(List(100) { "x".repeat(1_000) }).length <= DIAGNOSTIC_VALUE_MAX_LENGTH + 3)

        // Three levels are walked, and the fourth is reported by its size.
        assertEquals("[[[(3 elements)]]]", formatDiagnosticValue(listOf(listOf(listOf(listOf(1, 2, 3))))))
    }
}
