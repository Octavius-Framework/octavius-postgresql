package io.github.octaviusframework.migrations.discovery

import io.github.octaviusframework.migrations.MigrationException
import io.github.octaviusframework.migrations.MigrationExceptionReason
import io.github.octaviusframework.migrations.MigrationVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MigrationNamesTest {

    private fun parse(name: String) = MigrationNames.parse(name, "db/migration/$name.sql")

    @Test
    fun `reads the version, none for a repeatable, and the description with spaces for underscores`() {
        val versioned = parse("V3__create_table_castra")
        assertEquals(MigrationVersion.parse("3"), versioned.version)
        assertEquals("create table castra", versioned.description)

        val repeatable = parse("R__rebuild_views")
        assertNull(repeatable.version)
        assertEquals("rebuild views", repeatable.description)
    }

    @Test
    fun `a file and a class carry the same identity`() {
        // The point of one convention for both: a class never has to be constructed to find out what it is.
        val fromFile = MigrationNames.parse("V2.1__add_indexes", "V2.1__add_indexes.sql")
        val fromClass = MigrationNames.parse("V2_1__Add_indexes", "com.roma.migrations.V2_1__Add_indexes")

        assertEquals(fromFile.version, fromClass.version)
        assertEquals("add indexes", fromFile.description)
        assertEquals("Add indexes", fromClass.description)
    }

    // ---------------------------------------------------------------- refusals

    @Test
    fun `a name that is not one is refused, naming the file`() {
        val refused = listOf(
            "V2_add_indexes", "V__add_indexes", "V2.x__add_indexes", "V2__", "R__", "R2__rebuild_views",
            "X2__add_indexes", "v2__add_indexes", "r__rebuild_views"
        )
        for (name in refused) {
            val e = assertThrows<MigrationException>(name) { parse(name) }
            assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
            assertTrue(e.details!!.contains("db/migration/$name.sql"), e.details)
        }
    }
}
