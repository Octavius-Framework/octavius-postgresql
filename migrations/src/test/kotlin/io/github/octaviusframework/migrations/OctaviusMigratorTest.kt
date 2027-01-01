package io.github.octaviusframework.migrations

import io.github.octaviusframework.driver.exception.StatementException
import io.github.octaviusframework.driver.exception.StatementExceptionReason
import io.github.octaviusframework.driver.notice.NoticeHandler
import io.github.octaviusframework.driver.notice.PgNotice
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.migrations.execution.MigrationInfo
import io.github.octaviusframework.migrations.execution.MigrationReport
import io.github.octaviusframework.migrations.execution.MigrationStatus
import io.github.octaviusframework.migrations.fixtures.declared.DeclaredChecksums
import io.github.octaviusframework.migrations.history.MigrationState
import io.github.octaviusframework.migrations.history.MigrationType
import io.github.octaviusframework.testsupport.TestDatabase
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir

class OctaviusMigratorTest {

    private val schema = MigrationTestDatabase.SCHEMA

    @BeforeEach
    fun freshSchema() = MigrationTestDatabase.reset()

    companion object {
        /** An advisory lock in the single-key space, which the migrator's two-key lock never meets. */
        private const val HELD_KEY = 1_487_000_001L

        /** A role that owns nothing. Roles belong to the whole server, so the test that makes it drops it. */
        private const val LEGATE = "octavius_migrations_legate"

        @JvmStatic
        @AfterAll
        fun cleanUp() = MigrationTestDatabase.drop()
    }

    private fun <T> onSession(block: (OctaviusSession) -> T): T = MigrationTestDatabase.session().use(block)

    private fun migrate(config: MigratorConfig): MigrationReport =
        onSession { OctaviusMigrator.onSession(it, config).migrate() }

    private fun info(config: MigratorConfig): List<MigrationInfo> =
        onSession { OctaviusMigrator.onSession(it, config).info() }

    private fun validate(config: MigratorConfig): List<MigrationInfo> =
        onSession { OctaviusMigrator.onSession(it, config).validate() }

    /** Whether a table exists in the test schema. */
    private fun tableExists(name: String): Boolean = onSession { session ->
        session.createNativeQuery("SELECT to_regclass($1) IS NOT NULL").fetchFieldStrict("$schema.$name")
    }

    private fun creates(table: String) = "CREATE TABLE $schema.$table (id int);"

    private fun execute(sql: String) = onSession { it.createNativeQuery(sql).execute() }

    // ---------------------------------------------------------------- several histories

    /** A configuration for each of [names], reading the directory and keeping the history of that name. */
    private fun histories(dir: Path, vararg names: String): List<MigratorConfig> = names.map { name ->
        migrationConfig(dir.resolve(name).createDirectories()).copy(historyTable = name)
    }

    private fun migrateAll(configs: List<MigratorConfig>): List<MigrationReport> =
        OctaviusMigrator.migrateAll(MigrationTestDatabase.dataSource(), configs)

    @Test
    fun `several histories run in the order given, each keeping a record of its own`(@TempDir dir: Path) {
        val configs = histories(dir, "res_publica", "legiones")
        dir.resolve("res_publica/V1__first.sql").writeText(creates("first"))
        // The same version as in the other history, and it needs the table that one creates.
        dir.resolve("legiones/V1__fill_first.sql").writeText("INSERT INTO $schema.first VALUES (1);")

        val scripts = migrateAll(configs).map { report -> report.applied.map { it.script } }

        assertEquals(listOf(listOf("V1__first.sql"), listOf("V1__fill_first.sql")), scripts)
        assertTrue(migrateAll(configs).all { it.isEmpty() }, "a second run should find every history up to date")
    }

    @Test
    fun `a file that cannot be used in the last history stops them all before the first runs`(@TempDir dir: Path) {
        val configs = histories(dir, "res_publica", "legiones")
        dir.resolve("res_publica/V1__first.sql").writeText(creates("first"))
        dir.resolve("legiones/V1_one_underscore.sql").writeText("SELECT 1;")

        val e = assertThrows<MigrationException> { migrateAll(configs) }

        assertEquals(MigrationExceptionReason.INVALID_MIGRATION, e.reason)
        assertFalse(tableExists("first"), "nothing should have run")
    }

    @Test
    fun `a Kotlin migration maps a type from an earlier history, whichever instance applied it`(@TempDir dir: Path) {
        val earlier = histories(dir, "res_publica")
        migrateAll(earlier)
        // Behind the catalog's back, as another instance would, so the earlier history has nothing left to apply.
        execute("CREATE TYPE $schema.legio_status AS ENUM ('IN_GARRISON')")
        val mapping = MigratorConfig(
            sqlLocations = emptyList(),
            codePackages = listOf("io.github.octaviusframework.migrations.fixtures.mapping"),
            historySchema = schema,
            historyTable = "legiones"
        )

        val reports = migrateAll(earlier + mapping)

        assertEquals(listOf(0, 1), reports.map { it.applied.size })
    }

    // ---------------------------------------------------------------- the ordinary run

    @Test
    fun `applies the versioned migrations in version order, then the repeatable ones`(@TempDir dir: Path) {
        dir.resolve("V2__second.sql").writeText(creates("second"))
        dir.resolve("V1__first.sql").writeText(creates("first"))
        dir.resolve("V10__tenth.sql").writeText(creates("tenth"))
        // The view names a table a versioned migration creates, so it works only when run last.
        dir.resolve("R__view.sql").writeText("CREATE OR REPLACE VIEW $schema.v AS SELECT id FROM $schema.first;")

        val report = migrate(migrationConfig(dir))

        assertEquals(listOf("1", "2", "10", null), report.applied.map { it.version?.canonical })
        assertTrue(tableExists("first") && tableExists("second") && tableExists("tenth"))
    }

    @Test
    fun `a run draws no notices from the server, the first or any after it`(@TempDir dir: Path) {
        // The history schema is already there before the first run, as public is, so both runs meet objects
        // the bootstrap creates IF NOT EXISTS.
        dir.resolve("V1__first.sql").writeText(creates("first"))
        val notices = mutableListOf<PgNotice>()
        val dataSource = MigrationTestDatabase.dataSource().apply {
            noticeHandler = object : NoticeHandler {
                override fun handleNotice(notice: PgNotice) {
                    notices += notice
                }
            }
        }
        val migrator = OctaviusMigrator(dataSource, migrationConfig(dir))

        migrator.migrate()
        migrator.migrate()

        assertEquals(emptyList<String>(), notices.map { "${it.code} ${it.message}" })
    }

    @Test
    fun `the history records what ran`(@TempDir dir: Path) {
        dir.resolve("V1__create_first.sql").writeText(creates("first"))

        val applied = migrate(migrationConfig(dir)).applied.single()

        assertEquals("1", applied.version?.canonical)
        assertEquals("create first", applied.description)
        assertEquals(MigrationType.SQL, applied.type)
        assertEquals("V1__create_first.sql", applied.script)
        assertEquals(MigrationState.SUCCESS, applied.state)
        assertEquals(TestDatabase.USER, applied.installedBy)
    }

    @Test
    fun `a migration written in Kotlin runs too`() {
        val report = migrate(
            MigratorConfig(
                sqlLocations = emptyList(),
                codePackages = listOf("io.github.octaviusframework.migrations.fixtures.runnable"),
                historySchema = schema,
                historyTable = "history"
            )
        )

        assertEquals(listOf("20", "21"), report.applied.map { it.version?.canonical })
        assertEquals(MigrationType.CODE, report.applied.first().type)
        assertEquals("io.github.octaviusframework.migrations.fixtures.runnable.V20__Create_from_code", report.applied.first().script)
        assertTrue(tableExists("from_code"), "the code migration should have created its table")
        assertNull(report.applied.first().checksum, "a class records no checksum unless it declares one")
    }

    // ---------------------------------------------------------------- failure, in a transaction

    @Test
    fun `a failing transactional migration leaves nothing behind`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        dir.resolve("V2__broken.sql").writeText(
            creates("half_way") + "\nSELECT * FROM a_table_that_is_not_there;"
        )

        val e = assertThrows<StatementException> { migrate(migrationConfig(dir)) }

        assertEquals(StatementExceptionReason.UNDEFINED_OBJECT, e.reason)
        assertEquals(listOf("migration 2 broken (${dir.resolve("V2__broken.sql")})"), e.path)
        assertTrue(tableExists("first"), "the migration before the broken one stays applied")
        assertFalse(tableExists("half_way"), "the broken migration's own work must have rolled back")

        val rows = info(migrationConfig(dir))
        assertEquals(MigrationStatus.APPLIED, rows.first { it.version?.canonical == "1" }.status)
        assertEquals(
            MigrationStatus.PENDING,
            rows.first { it.version?.canonical == "2" }.status,
            "a transactional failure leaves no row, so the migration is simply pending again"
        )
    }

    // ---------------------------------------------------------------- failure, outside a transaction

    @Test
    fun `a failing non-transactional migration keeps what it managed and says where it stopped`(
        @TempDir dir: Path
    ) {
        dir.resolve("V1__partly.sql").writeText(
            """
            -- octavius:no-transaction
            ${creates("made_it")}
            SELECT * FROM a_table_that_is_not_there;
            ${creates("never_reached")}
            """.trimIndent()
        )

        val e = assertThrows<StatementException> { migrate(migrationConfig(dir)) }

        assertEquals(
            listOf(
                "statement 2 of 3, line 3",
                "migration 1 partly (${dir.resolve("V1__partly.sql")}), outside a transaction"
            ),
            e.path
        )
        assertTrue(tableExists("made_it"), "statements before the failure stay applied")
        assertFalse(tableExists("never_reached"), "statements after it never ran")

        val row = info(migrationConfig(dir)).single().applied!!
        assertEquals(MigrationState.FAILED, row.state)
        assertEquals(2, row.failedStatement, "the second statement is the one that failed")
    }

    @Test
    fun `a run refuses to go on while a migration is left half-applied`(@TempDir dir: Path) {
        dir.resolve("V1__partly.sql").writeText(
            "-- octavius:no-transaction\n${creates("made_it")}\nSELECT * FROM nope;"
        )
        assertThrows<StatementException> { migrate(migrationConfig(dir)) }

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }

        assertEquals(MigrationExceptionReason.HISTORY_INCOMPLETE, e.reason)
        assertTrue(e.details!!.contains("statement 2"), "should say where it stopped: ${e.details}")
    }

    @Test
    fun `a half-applied migration finished by hand is gone past once its row says SUCCESS`(@TempDir dir: Path) {
        leaveHalfApplied(dir)

        execute(creates("missing"))
        execute("UPDATE $schema.history SET state = 'SUCCESS' WHERE version = '1'")

        assertEquals(listOf("after it"), migrate(migrationConfig(dir)).applied.map { it.description })
    }

    /** Version 1 makes its first table and fails on its second statement, with version 2 waiting behind it. */
    private fun leaveHalfApplied(dir: Path) {
        dir.resolve("V1__partly.sql").writeText(
            "-- octavius:no-transaction\n${creates("made_it")}\nSELECT * FROM $schema.missing;"
        )
        dir.resolve("V2__after_it.sql").writeText(creates("after_it"))
        assertThrows<StatementException> { migrate(migrationConfig(dir)) }
    }

    // ---------------------------------------------------------------- validation

    @Test
    fun `a migration that changed after it ran is refused`(@TempDir dir: Path) {
        val file = dir.resolve("V1__first.sql")
        file.writeText(creates("first"))
        migrate(migrationConfig(dir))

        file.writeText(creates("first") + "\n-- and one more thought")

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.VALIDATION_FAILED, e.reason)
        assertTrue(e.details!!.contains("ran with checksum"), "should show both checksums: ${e.details}")
    }

    @Test
    fun `only the line endings changing is not a change`(@TempDir dir: Path) {
        val file = dir.resolve("V1__first.sql")
        file.writeText(creates("first") + "\n")
        migrate(migrationConfig(dir))

        file.writeText(creates("first").replace("\n", "\r\n") + "\r\n\r\n")

        // The whole reason the checksum normalises: this is one checkout meeting another, not an edit.
        assertTrue(migrate(migrationConfig(dir)).isEmpty())
    }

    @Test
    fun `a migration the database ran and the disk has lost is refused`(@TempDir dir: Path) {
        val file = dir.resolve("V1__first.sql")
        file.writeText(creates("first"))
        migrate(migrationConfig(dir))

        java.nio.file.Files.delete(file)
        dir.resolve("V2__second.sql").writeText(creates("second"))

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.VALIDATION_FAILED, e.reason)
        assertTrue(e.details!!.contains("1 first"), "should name the missing migration: ${e.details}")
    }

    @Test
    fun `a release older than the database goes past what a newer one applied`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        val newer = dir.resolve("V2__second.sql")
        newer.writeText(creates("second"))
        migrate(migrationConfig(dir))

        // The release before, which never had V2, starting against the database its successor migrated
        java.nio.file.Files.delete(newer)

        assertTrue(migrate(migrationConfig(dir)).isEmpty())
        assertEquals(listOf(MigrationStatus.APPLIED, MigrationStatus.NEWER), info(migrationConfig(dir)).map { it.status })
    }

    @Test
    fun `a history with no versioned migration found to measure it against is missing, not newer`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        migrate(migrationConfig(dir))

        // A location holding the wrong files: nothing versioned, so no end of what the application has
        java.nio.file.Files.delete(dir.resolve("V1__first.sql"))
        dir.resolve("R__view.sql").writeText("CREATE OR REPLACE VIEW $schema.v AS SELECT 1 AS n;")

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.VALIDATION_FAILED, e.reason)
    }

    @Test
    fun `a migration arriving below one already applied is refused`(@TempDir dir: Path) {
        dir.resolve("V2__second.sql").writeText(creates("second"))
        migrate(migrationConfig(dir))

        dir.resolve("V1__late_arrival.sql").writeText(creates("late"))

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.VALIDATION_FAILED, e.reason)
        assertTrue(e.details!!.contains("outOfOrder"), "should name the way out: ${e.details}")
    }

    @Test
    fun `out of order applies the late arrival when it is allowed`(@TempDir dir: Path) {
        dir.resolve("V2__second.sql").writeText(creates("second"))
        migrate(migrationConfig(dir))

        dir.resolve("V1__late_arrival.sql").writeText(creates("late"))
        val report = migrate(migrationConfig(dir).copy(outOfOrder = true))

        assertEquals(listOf("1"), report.applied.map { it.version?.canonical })
        assertTrue(tableExists("late"))
    }

    // ---------------------------------------------------------------- placeholders

    @Test
    fun `a placeholder is pasted into the sql the server runs`(@TempDir dir: Path) {
        dir.resolve("V1__create.sql").writeText($$"""CREATE TABLE $$schema.${tab} (id int);""")

        val report = migrate(migrationConfig(dir).copy(placeholders = mapOf("tab" to "castra_roma")))

        assertEquals(1, report.applied.size)
        assertTrue(tableExists("castra_roma"), "the placeholder should have named the table")
    }

    @Test
    fun `changing a placeholder value is not a change to the migration`(@TempDir dir: Path) {
        // The checksum is the file's and not the filled-in text's, which is the whole reason one migration
        // can be deployed with a different value per environment: were it the other way round, the first run
        // anywhere would leave every other environment refusing the file as changed.
        dir.resolve("V1__create.sql").writeText($$"""CREATE TABLE $$schema.${tab} (id int);""")
        migrate(migrationConfig(dir).copy(placeholders = mapOf("tab" to "castra_dev")))

        val second = migrate(migrationConfig(dir).copy(placeholders = mapOf("tab" to "castra_prod")))

        assertTrue(second.isEmpty(), "the second run should have found the database up to date")
        assertTrue(tableExists("castra_dev"), "the first value is what ran")
        assertFalse(tableExists("castra_prod"), "and the second run should not have run it again")
    }

    // ---------------------------------------------------------------- repeatable

    @Test
    fun `a repeatable migration runs again once its content changes`(@TempDir dir: Path) {
        val file = dir.resolve("R__view.sql")
        file.writeText("CREATE OR REPLACE VIEW $schema.v AS SELECT 1 AS n;")
        assertEquals(1, migrate(migrationConfig(dir)).applied.size)

        assertTrue(migrate(migrationConfig(dir)).isEmpty(), "unchanged, so there was nothing to do")

        file.writeText("CREATE OR REPLACE VIEW $schema.v AS SELECT 2 AS n;")
        assertEquals(1, migrate(migrationConfig(dir)).applied.size, "changed, so it should run again")

        val n = onSession { it.createNativeQuery("SELECT n FROM $schema.v").fetchFieldStrict<Int>() }
        assertEquals(2, n)
        assertEquals(1, info(migrationConfig(dir)).count { it.version == null }, "one row for it, however often it ran")
    }

    @Test
    fun `a renamed repeatable migration runs under its new name and the old one is walked past`(@TempDir dir: Path) {
        val file = dir.resolve("R__view.sql")
        file.writeText("CREATE OR REPLACE VIEW $schema.v AS SELECT 1 AS n;")
        migrate(migrationConfig(dir))

        java.nio.file.Files.move(file, dir.resolve("R__01_view.sql"))

        assertEquals(listOf("01 view"), migrate(migrationConfig(dir)).applied.map { it.description })
        assertEquals(
            mapOf("01 view" to MigrationStatus.APPLIED, "view" to MigrationStatus.RETIRED),
            info(migrationConfig(dir)).associate { it.description to it.status }
        )
    }

    @Test
    fun `a repeatable migration left half-applied still stops the run once its file is gone`(@TempDir dir: Path) {
        val file = dir.resolve("R__partly.sql")
        file.writeText("-- octavius:no-transaction\n${creates("made_it")}\nSELECT * FROM nope;")
        assertThrows<StatementException> { migrate(migrationConfig(dir)) }

        java.nio.file.Files.delete(file)

        val e = assertThrows<MigrationException> { migrate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.HISTORY_INCOMPLETE, e.reason)
    }

    // ---------------------------------------------------------------- baseline and target

    @Test
    fun `a baseline adopts a database at a version and skips what is below it`(@TempDir dir: Path) {
        dir.resolve("V1__already_there.sql").writeText("SELECT * FROM a_table_that_is_not_there;")
        dir.resolve("V2__also_there.sql").writeText("SELECT * FROM nor_this_one;")
        dir.resolve("V3__the_new_one.sql").writeText(creates("the_new_one"))

        // The first two would fail if they ran. That they do not is the assertion.
        val report = migrate(migrationConfig(dir).copy(baselineVersion = "2"))

        assertEquals(listOf("3"), report.applied.map { it.version?.canonical })
        assertTrue(tableExists("the_new_one"))
    }

    @Test
    fun `a baseline given after a run that failed on what was already there adopts the database`(@TempDir dir: Path) {
        execute(creates("first"))
        dir.resolve("V1__first.sql").writeText(creates("first"))
        dir.resolve("V2__second.sql").writeText(creates("second"))
        val failure = assertThrows<StatementException> { migrate(migrationConfig(dir)) }
        assertEquals("42P07", failure.sqlState)

        val report = migrate(migrationConfig(dir).copy(baselineVersion = "1"))

        assertEquals(listOf("2"), report.applied.map { it.version?.canonical })
    }

    @Test
    fun `a baseline is only written for a database with no history at all`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        migrate(migrationConfig(dir))

        dir.resolve("V2__second.sql").writeText(creates("second"))
        val report = migrate(migrationConfig(dir).copy(baselineVersion = "5"))

        assertEquals(
            listOf("2"), report.applied.map { it.version?.canonical },
            "a database that already had a history table has already been adopted"
        )
    }

    @Test
    fun `target stops the run before a higher version`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        dir.resolve("V2__second.sql").writeText(creates("second"))
        dir.resolve("V3__third.sql").writeText(creates("third"))

        val report = migrate(migrationConfig(dir).copy(target = "2"))

        assertEquals(listOf("1", "2"), report.applied.map { it.version?.canonical })
        assertFalse(tableExists("third"))
        assertEquals(
            MigrationStatus.ABOVE_TARGET,
            info(migrationConfig(dir).copy(target = "2")).first { it.version?.canonical == "3" }.status
        )
    }

    // ---------------------------------------------------------------- info and validate

    @Test
    fun `info and validate create nothing, and leave what is pending pending`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))

        assertEquals(listOf(MigrationStatus.PENDING), info(migrationConfig(dir)).map { it.status })
        assertEquals(listOf(MigrationStatus.PENDING), validate(migrationConfig(dir)).map { it.status })
        assertFalse(tableExists("history"), "neither may bring the history table into being")
    }

    @Test
    fun `info reports a drifted checksum that validate refuses`(@TempDir dir: Path) {
        val file = dir.resolve("V1__first.sql")
        file.writeText(creates("first"))
        migrate(migrationConfig(dir))
        file.writeText(creates("first") + "\n-- changed")

        val info = info(migrationConfig(dir)).single()
        assertEquals(MigrationStatus.CHANGED, info.status)
        assertTrue(info.checksum != info.applied?.checksum, "both checksums should be there to compare")

        val e = assertThrows<MigrationException> { validate(migrationConfig(dir)) }
        assertEquals(MigrationExceptionReason.VALIDATION_FAILED, e.reason)
    }

    @Test
    fun `validate waits out a run in progress rather than calling it half-applied`(@TempDir dir: Path) {
        // Outside a transaction a migration is recorded RUNNING before its first statement, the same row a run
        // that died in the middle leaves. This one stays on its first statement until the test lets it go.
        dir.resolve("V1__held.sql").writeText(
            "-- octavius:no-transaction\nSELECT pg_advisory_lock($HELD_KEY);\nSELECT pg_advisory_unlock($HELD_KEY);"
        )
        val pool = Executors.newFixedThreadPool(2)
        try {
            val (migrating, validating) = onSession { holder ->
                holder.createNativeQuery("SELECT pg_advisory_lock($HELD_KEY)").execute(ignoreRows = true)
                try {
                    val migrating = pool.submit<MigrationReport> { migrate(migrationConfig(dir)) }
                    awaitAdvisoryWaiter()
                    val validating = pool.submit<List<MigrationInfo>> { validate(migrationConfig(dir)) }
                    assertThrows<TimeoutException> { validating.get(500, TimeUnit.MILLISECONDS) }
                    migrating to validating
                } finally {
                    holder.createNativeQuery("SELECT pg_advisory_unlock($HELD_KEY)").execute(ignoreRows = true)
                }
            }

            assertEquals(1, migrating.get(10, TimeUnit.SECONDS).applied.size)
            assertEquals(listOf(MigrationStatus.APPLIED), validating.get(10, TimeUnit.SECONDS).map { it.status })
        } finally {
            pool.shutdownNow()
        }
    }

    /** Waits until a backend is queued for an advisory lock here. */
    private fun awaitAdvisoryWaiter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (true) {
            val waiting = onSession { session ->
                session.createNativeQuery(
                    """
                    SELECT count(*) FROM pg_locks
                    WHERE locktype = 'advisory' AND NOT granted
                      AND database = (SELECT oid FROM pg_database WHERE datname = current_database())
                    """.trimIndent()
                ).fetchFieldStrict<Long>()
            }
            if (waiting > 0) return
            check(System.nanoTime() < deadline) { "no backend ever queued for an advisory lock" }
            Thread.sleep(20)
        }
    }

    // ---------------------------------------------------------------- what a migration may look like

    @Test
    fun `a private class runs as any other does`() {
        val report = migrate(
            MigratorConfig(
                sqlLocations = emptyList(),
                codePackages = listOf("io.github.octaviusframework.migrations.fixtures.hidden"),
                historySchema = schema,
                historyTable = "history"
            )
        )

        assertEquals(listOf("Is private"), report.applied.map { it.description })
    }

    @Test
    fun `a file saved with a byte-order mark runs, directive included, and is the same file without it`(@TempDir dir: Path) {
        val table = dir.resolve("V1__first.sql")
        table.writeText("\uFEFF" + creates("first"))
        // Refused in a transaction, so it runs only where the directive was read.
        dir.resolve("V2__vacuum.sql").writeText("\uFEFF-- octavius:no-transaction\nVACUUM $schema.first;")

        assertEquals(2, migrate(migrationConfig(dir)).applied.size)

        table.writeText(creates("first"))
        assertEquals(MigrationStatus.APPLIED, validate(migrationConfig(dir)).first().status)
    }

    // ---------------------------------------------------------------- a checksum declared in Kotlin

    private val declared = MigratorConfig(
        sqlLocations = emptyList(),
        codePackages = listOf("io.github.octaviusframework.migrations.fixtures.declared"),
        historySchema = schema,
        historyTable = "history"
    )

    @Test
    fun `a versioned code migration whose declared checksum changed is refused`() {
        DeclaredChecksums.versioned = 3
        migrate(declared)
        DeclaredChecksums.versioned = 4

        val info = info(declared).single { it.version != null }
        assertEquals(MigrationStatus.CHANGED, info.status)
        assertEquals(4L to 3L, info.checksum to info.applied?.checksum)
        assertEquals(
            MigrationExceptionReason.VALIDATION_FAILED,
            assertThrows<MigrationException> { migrate(declared) }.reason
        )
    }

    @Test
    fun `a repeatable code migration that declares a checksum runs again only once it changes`() {
        DeclaredChecksums.versioned = 3
        DeclaredChecksums.repeatable = 7
        migrate(declared)

        assertTrue(migrate(declared).isEmpty(), "unchanged, so there was nothing to do")

        DeclaredChecksums.repeatable = 8
        assertEquals(listOf("Declares a checksum"), migrate(declared).applied.map { it.description })
    }

    // ---------------------------------------------------------------- a role with few rights

    @Test
    fun `a role that may not create schemas migrates in one that is there`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))
        val config = migrationConfig(dir)
        fun migrateAsLegate() = onSession { session ->
            session.createNativeQuery("SET ROLE $LEGATE").execute()
            OctaviusMigrator.onSession(session, config).migrate()
        }

        execute("CREATE ROLE $LEGATE; GRANT USAGE, CREATE ON SCHEMA $schema TO $LEGATE")
        try {
            assertEquals(1, migrateAsLegate().applied.size)

            // With the history table there, a run that has nothing to apply creates nothing at all.
            execute("REVOKE CREATE ON SCHEMA $schema FROM $LEGATE")
            assertTrue(migrateAsLegate().isEmpty())
        } finally {
            execute("DROP OWNED BY $LEGATE; DROP ROLE $LEGATE")
        }
    }

    // ---------------------------------------------------------------- a migration that throws

    @Test
    fun `a code migration that throws is reported with what it threw`() {
        val e = assertThrows<MigrationException> {
            migrate(
                MigratorConfig(
                    sqlLocations = emptyList(),
                    codePackages = listOf("io.github.octaviusframework.migrations.fixtures.throwing"),
                    historySchema = schema,
                    historyTable = "history"
                )
            )
        }

        assertEquals(MigrationExceptionReason.MIGRATION_FAILED, e.reason)
        assertTrue(e.path.single().contains("V30"), "should name the migration: ${e.path}")
        assertEquals("the aqueduct is dry", e.cause?.message, "the original failure should still be the cause")
    }

    @Test
    fun `a code migration that cannot be built fails in its turn, after the ones before it`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))

        val e = assertThrows<MigrationException> {
            migrate(
                migrationConfig(dir).copy(
                    codePackages = listOf("io.github.octaviusframework.migrations.fixtures.unbuildable")
                )
            )
        }

        assertEquals(MigrationExceptionReason.MIGRATION_FAILED, e.reason)
        assertTrue(e.path.single().contains("V41"), "should name the migration: ${e.path}")
        assertEquals("the quarry is closed", e.cause?.message, "the constructor's own failure should be the cause")
        assertTrue(tableExists("first"), "the migration before it stays applied")
    }

    @Test
    fun `a code migration whose static initialiser throws is reported with what it threw`(@TempDir dir: Path) {
        val e = assertThrows<MigrationException> {
            migrate(
                migrationConfig(dir).copy(
                    codePackages = listOf("io.github.octaviusframework.migrations.fixtures.brokeninit")
                )
            )
        }

        assertEquals(MigrationExceptionReason.MIGRATION_FAILED, e.reason)
        assertTrue(e.path.single().contains("V42"), "should name the migration: ${e.path}")
        assertEquals("the granary is empty", e.cause?.message, "the initialiser's own failure should be the cause")
        assertTrue(e.details!!.contains("the granary is empty"), "should say what it threw: ${e.details}")
    }

    // ---------------------------------------------------------------- the session it is given

    @Test
    fun `a session already inside a transaction is refused`(@TempDir dir: Path) {
        dir.resolve("V1__first.sql").writeText(creates("first"))

        val e = assertThrows<MigrationException> {
            MigrationTestDatabase.session().use { session ->
                session.autoCommit = false
                OctaviusMigrator.onSession(session, migrationConfig(dir)).migrate()
            }
        }

        assertEquals(MigrationExceptionReason.CONFIGURATION, e.reason)
    }
}
