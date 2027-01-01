package io.github.octaviusframework.migrations.discovery

import io.github.octaviusframework.migrations.MigrationException
import io.github.octaviusframework.migrations.MigrationExceptionReason
import io.github.octaviusframework.migrations.MigratorConfig
import io.github.octaviusframework.migrations.fixtures.staticinit.StaticInitWitness
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.net.URLClassLoader
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText

class MigrationDiscoveryTest {

    private val fixtures = "io.github.octaviusframework.migrations.fixtures"

    private fun discover(
        sqlLocations: List<String> = emptyList(),
        codePackages: List<String> = emptyList(),
        placeholders: Map<String, String> = emptyMap()
    ) = MigrationDiscovery.discover(
        MigratorConfig(sqlLocations = sqlLocations, codePackages = codePackages, placeholders = placeholders)
    )

    // ------------------------------------------------------------- from the classpath

    @Test
    fun `finds the sql migrations on the classpath, however the location is written`() {
        // A README.md sits next to these three, and is not one of them.
        val locations = listOf(
            "testmigrations/basic", "classpath:testmigrations/basic", "/testmigrations/basic/", "./testmigrations/basic",
            "testmigrations\\basic", "testmigrations/basics/../basic", "testmigrations/b*c", "**/basic"
        )
        for (location in locations) {
            val found = discover(sqlLocations = listOf(location))
            assertEquals(listOf("1", "2.1", null), found.map { it.version?.canonical }, location)
            assertEquals(listOf("create castra", "add index", "rebuild views"), found.map { it.description })

            assertEquals("V1__create_castra.sql", found.first().script)
            assertEquals("classpath:testmigrations/basic/V1__create_castra.sql", found.first().origin)
        }
    }

    // ------------------------------------------------------------- from a directory

    @Test
    fun `takes the sql files of a directory and those under it, the suffix in either case and no other`(@TempDir dir: Path) {
        dir.resolve("nested").createDirectories()
        for (file in listOf("V7__plain.sql", "V8__shouting.SQL", "V9__not_really.psql", "nested/V10__deeper.sql")) {
            dir.resolve(file).writeText("SELECT 1;")
        }
        assertEquals(
            listOf("V7__plain.sql", "V8__shouting.SQL", "V10__deeper.sql"),
            discover(sqlLocations = listOf("filesystem:$dir")).map { it.script }
        )
    }

    @Test
    fun `a directory that is not there is refused, not scanned into nothing`(@TempDir dir: Path) {
        val missing = dir.resolve("nowhere")

        val e = assertThrows<MigrationException> { discover(sqlLocations = listOf("filesystem:$missing")) }

        assertEquals(MigrationExceptionReason.CONFIGURATION, e.reason)
        assertTrue(e.details!!.contains("nowhere"), "the refusal should name the path: ${e.details}")
    }

    @Test
    fun `a value carrying transaction control is refused like any other`(@TempDir dir: Path) {
        // Substitution happens before the rules read the file, so what they check is what the server gets.
        dir.resolve("V11__sneaky.sql").writeText($$"""CREATE TABLE castra (id int); ${tail}""")

        val e = assertThrows<MigrationException> {
            discover(sqlLocations = listOf("filesystem:$dir"), placeholders = mapOf("tail" to "COMMIT;"))
        }

        assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
        assertTrue(e.details!!.contains("COMMIT"), "the refusal should name the statement: ${e.details}")
    }

    // ------------------------------------------------------------- from classes

    @Test
    fun `finds the code migrations and reads them from their names`() {
        val found = discover(codePackages = listOf("$fixtures.good"))

        assertEquals(listOf("5", "6.1", null), found.map { it.version?.canonical })
        assertEquals(listOf("Backfill provinces", "Rename legions", "Rebuild indexes"), found.map { it.description })
    }

    @Test
    fun `a class that cannot be built, or is not named as a migration, is refused at the scan by its name`() {
        val refused = mapOf("noctor" to "V7__Needs_an_argument", "objects" to "V61__Is_an_object", "badname" to "NotAMigrationName")
        for ((fixture, className) in refused) {
            val e = assertThrows<MigrationException>(fixture) { discover(codePackages = listOf("$fixtures.$fixture")) }
            assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
            assertTrue(e.details!!.contains(className), "should name the class: ${e.details}")
        }
    }

    @Test
    fun `the scan loads a migration class without running its static initialiser`() {
        // The property the whole design rests on, and the reason the class is loaded at the scan at all:
        // loading is not initialising. If this ever flips, discovery starts running arbitrary code at
        // startup for migrations that ran months ago.
        assertFalse(
            StaticInitWitness.ran,
            "something initialised the fixture before this test - it cannot say anything then"
        )

        val found = discover(codePackages = listOf("$fixtures.staticinit"))

        assertEquals(1, found.size)
        assertFalse(StaticInitWitness.ran, "the scan must not have run the class's static initialiser")

        // And the other half: building it does.
        (found.single() as DiscoveredMigration.Code).migrationClass.getDeclaredConstructor().newInstance()
        assertTrue(StaticInitWitness.ran, "constructing the migration should have run it")
    }

    // ------------------------------------------------------------- order

    @Test
    fun `versioned migrations run in version order and repeatable ones last`() {
        val found = discover(
            sqlLocations = listOf("testmigrations/basic"),
            codePackages = listOf("$fixtures.good")
        )

        assertEquals(listOf("1", "2.1", "5", "6.1", null, null), found.map { it.version?.canonical })
        // Repeatables at the end because they lean on the schema the versioned ones just built, and
        // among themselves by description - a class and a file order against each other by what they
        // say, not by whether a package name sorts before a file name.
        assertEquals(
            listOf("Rebuild indexes", "rebuild views"),
            found.takeLast(2).map { it.description }
        )
    }

    // ------------------------------------------------------------- several configs, one scan

    @Test
    fun `configs scanned together each find what lies under their own places`(@TempDir dir: Path) {
        dir.resolve("V9__from_a_directory.sql").writeText("SELECT 1;")
        // basics begins with the name of basic, and testmigrations holds them both.
        val expected = listOf(
            MigratorConfig(sqlLocations = listOf("testmigrations/basic")) to listOf("create castra", "add index", "rebuild views"),
            MigratorConfig(sqlLocations = listOf("testmigrations/basics")) to listOf("create vexilla"),
            MigratorConfig(sqlLocations = listOf("testmigrations")) to
                listOf("create castra", "add index", "create vexilla", "rebuild views"),
            MigratorConfig(sqlLocations = listOf("filesystem:$dir")) to listOf("from a directory"),
            MigratorConfig(sqlLocations = emptyList(), codePackages = listOf("$fixtures.good")) to
                listOf("Backfill provinces", "Rename legions", "Rebuild indexes"),
            MigratorConfig(sqlLocations = emptyList(), codePackages = listOf("$fixtures.runnable")) to
                listOf("Create from code", "Fill from code")
        )

        val found = MigrationDiscovery.discoverAll(expected.map { it.first })

        assertEquals(expected.map { it.second }, found.map { migrations -> migrations.map { it.description } })
    }

    @Test
    fun `configs with class loaders of their own each read the classpath of theirs`(@TempDir dir: Path) {
        // Two plugins, as a host would load them: the same path in both, and a different file under it.
        fun plugin(name: String): ClassLoader {
            val path = dir.resolve("$name/db/migration").createDirectories()
            path.resolve("V1__from_$name.sql").writeText("SELECT 1;")
            return URLClassLoader(arrayOf(dir.resolve(name).toUri().toURL()), null)
        }
        val gallia = MigratorConfig(classLoader = plugin("gallia"))
        val hispania = MigratorConfig(classLoader = plugin("hispania"))

        // The one in the middle shares no scan with its neighbours, and still comes back in the middle.
        val found = MigrationDiscovery.discoverAll(listOf(gallia, hispania, gallia.copy(historyTable = "other")))

        assertEquals(listOf("from gallia", "from hispania", "from gallia"), found.map { it.single().description })
    }

    // ------------------------------------------------------------- refusals

    @Test
    fun `the same repeatable in two locations is refused`(@TempDir dir: Path) {
        // A repeatable has no version, so nothing but the script rule can catch this one - which is what
        // makes it the case worth testing. Two versioned files sharing a name share a version too, and would
        // be caught either way.
        dir.resolve("R__rebuild_views.sql").writeText("SELECT 1;")

        val e = assertThrows<MigrationException> {
            discover(sqlLocations = listOf("testmigrations/basic", "filesystem:$dir"))
        }

        assertEquals(MigrationExceptionReason.DUPLICATE_MIGRATION, e.reason)
        assertTrue(e.details!!.contains("R__rebuild_views.sql"), "should name the file: ${e.details}")
    }

    @Test
    fun `two migrations claiming one version are refused, two files or a file and a class`(@TempDir dir: Path) {
        // Not the same file name, and trailing zeroes do not make 1.0 a different version from 1.
        dir.resolve("V1.0__also_first.sql").writeText("SELECT 1;")
        dir.resolve("V5__also_fifth.sql").writeText("SELECT 1;")
        val clashes = listOf(
            { discover(sqlLocations = listOf("testmigrations/basic", "filesystem:$dir")) },
            { discover(sqlLocations = listOf("filesystem:$dir"), codePackages = listOf("$fixtures.good")) }
        )
        for (clash in clashes) {
            val e = assertThrows<MigrationException> { clash() }
            assertEquals(MigrationExceptionReason.DUPLICATE_MIGRATION, e.reason)
        }
    }

    @Test
    fun `nowhere to look is refused`() {
        val e = assertThrows<MigrationException> { discover() }
        assertEquals(MigrationExceptionReason.CONFIGURATION, e.reason)
    }

    @Test
    fun `a location that matches nothing is not an error`() {
        // An application whose migrations are all still ahead of it is a real state. It gets a warning.
        assertTrue(discover(sqlLocations = listOf("testmigrations/nothing-here")).isEmpty())
    }
}
