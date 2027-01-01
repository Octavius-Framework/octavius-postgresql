package io.github.octaviusframework.migrations.discovery

import io.github.octaviusframework.migrations.MigrationException
import io.github.octaviusframework.migrations.MigrationExceptionReason
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MigrationPlaceholdersTest {

    private fun resolve(content: String, vararg placeholders: Pair<String, String>) =
        MigrationPlaceholders.resolve(content, "V1__x.sql", placeholders.toMap())

    // ------------------------------------------------------------- switched off

    @Test
    fun `an empty map leaves the file exactly as it was`() {
        // The whole cost of this feature to a project that never asked for it: a seed row holding a template
        // is not a migration anybody has to go and escape.
        val content = $$"""INSERT INTO templates (body) VALUES ('Salve, ${name}');"""
        assertEquals(content, MigrationPlaceholders.resolve(content, "V1__x.sql", emptyMap()))
    }

    // ------------------------------------------------------------- substitution

    @Test
    fun `a placeholder is replaced everywhere it appears, with the text its value is`() {
        // A paste, not a parameter: nothing is quoted on the way in.
        assertEquals(
            "CREATE SCHEMA roma; INSERT INTO roma.settings VALUES ('two words');",
            resolve($$"""CREATE SCHEMA ${s}; INSERT INTO ${s}.settings VALUES ('${label}');""", "s" to "roma", "label" to "two words")
        )
    }

    @Test
    fun `a value that looks like a placeholder is not substituted again`() {
        // One pass. Otherwise a value could reach back for another key, and what a file expanded to would
        // depend on the order the map happened to be read in.
        assertEquals(
            $$"""INSERT INTO templates VALUES ('${inner}');""",
            resolve(
                $$"""INSERT INTO templates VALUES ('${outer}');""",
                "outer" to $$"""${inner}""",
                "inner" to "never reached"
            )
        )
    }

    // ------------------------------------------------------------- the escape

    @Test
    fun `a backslash makes one ordinary text, and leaves those around it alone`() {
        assertEquals(
            $$"""INSERT INTO templates VALUES ('roma', 'Salve, ${name}');""",
            resolve(
                $$"""INSERT INTO templates VALUES ('${schema}', 'Salve, \${name}');""",
                "schema" to "roma",
                "name" to "unused"
            )
        )
    }

    // ------------------------------------------------------------- refusals

    @Test
    fun `a placeholder with no value is refused, naming it, its line and what is configured`() {
        val e = assertThrows<MigrationException> {
            resolve("SELECT 1;\nSELECT 2;\n" + $$"""INSERT INTO settings VALUES ('${tenant}');""", "schema" to "roma")
        }
        assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
        for (named in listOf("tenant", "line 3", "schema")) assertTrue(e.details!!.contains(named), e.details)
    }
}
