package io.github.octaviusframework.migrations.discovery

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class MigrationChecksumTest {

    private val script = "CREATE TABLE castra (id serial PRIMARY KEY);\nCREATE INDEX i ON castra (id);\n"

    // ------------------------------------------------ what a checkout is allowed to change

    @Test
    fun `line endings and whitespace at the end of the file do not change the checksum`() {
        // Windows with core.autocrlf against Linux CI is the same file in two byte sequences.
        val sameFile = listOf(script.replace("\n", "\r\n"), script.replace("\n", "\r"), script.trimEnd(), "$script\n\n   \t")
        for (written in sameFile) assertEquals(MigrationChecksum.of(script), MigrationChecksum.of(written))
    }

    // ------------------------------------------------ what an edit is

    @Test
    fun `whitespace inside the file counts as an edit`() {
        // Normalising this away too would be over-reaching: reformatting a migration the database has a
        // record of is a change to it, and the checksum exists to say so.
        assertNotEquals(
            MigrationChecksum.of(script),
            MigrationChecksum.of(script.replace("CREATE TABLE", "CREATE  TABLE"))
        )
    }

    // ------------------------------------------------ the range it is stored in

    @Test
    fun `checksums are never negative and do use the upper half of the range`() {
        val checksums = (1..500).map { MigrationChecksum.of("SELECT $it FROM castra WHERE id = $it") }

        assertTrue(checksums.all { it >= 0 }, "CRC32 is unsigned; a negative one means it was squeezed into an Int")
        // Without this the test above could pass on 500 small numbers and prove nothing about the range.
        assertTrue(
            checksums.any { it > Int.MAX_VALUE },
            "no sample exceeded Int.MAX_VALUE, so this says nothing about what an Int would have done"
        )
    }
}
