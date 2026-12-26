package io.github.octaviusframework.migrations

import io.github.octaviusframework.migrations.execution.MigrationReport
import java.nio.file.Path
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.io.path.writeText
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir

/**
 * Applications coming up at the same time against one database.
 *
 * This is the case the advisory lock exists for, and the one that is invisible in a single-threaded suite: a
 * migrator that took no lock at all passes every other test in this module.
 */
class MigratorConcurrencyTest {

    private val schema = MigrationTestDatabase.SCHEMA

    @BeforeEach
    fun freshSchema() = MigrationTestDatabase.reset()

    companion object {
        @JvmStatic
        @AfterAll
        fun cleanUp() = MigrationTestDatabase.drop()
    }

    /** Runs [count] migrations concurrently, all released from the same starting line. */
    private fun raceOf(count: Int, dir: Path): List<Result<MigrationReport>> {
        val startingLine = CyclicBarrier(count)
        val results = arrayOfNulls<Result<MigrationReport>>(count)

        val threads = (0 until count).map { index ->
            thread {
                results[index] = runCatching {
                    startingLine.await(10, TimeUnit.SECONDS)
                    MigrationTestDatabase.session().use { session ->
                        OctaviusMigrator.onSession(session, migrationConfig(dir)).migrate()
                    }
                }
            }
        }
        threads.forEach { it.join(30_000) }

        return results.map { it ?: Result.failure(AssertionError("a migrator never finished")) }
    }

    @Test
    fun `migrators starting together all go through, and one of them applies everything`(@TempDir dir: Path) {
        for (n in 1..3) {
            dir.resolve("V${n}__table_$n.sql").writeText("CREATE TABLE $schema.table_$n (id int);")
        }

        val results = raceOf(count = 3, dir = dir)

        // Without the lock a second migrator running the same CREATE TABLE fails outright.
        results.forEachIndexed { index, result ->
            assertTrue(result.isSuccess, "migrator $index failed: ${result.exceptionOrNull()}")
        }
        val reports = results.map { it.getOrThrow() }
        // Not "the first one": which of them wins the lock is the scheduler's business.
        assertEquals(listOf(0, 0, 3), reports.map { it.applied.size }.sorted())

        val rows = MigrationTestDatabase.session().use { session ->
            session.createNativeQuery("SELECT count(*) FROM $schema.history").fetchFieldStrict<Long>()
        }
        assertEquals(3L, rows, "three migrations, three rows, however many migrators there were")
    }

    @Test
    fun `a migrator waiting for its turn does not hold up an index built CONCURRENTLY`(@TempDir dir: Path) {
        // The build ends by waiting out every snapshot older than it, and a statement waiting for the lock would hold
        // one. The sleep lets the second migrator start waiting before the build does.
        dir.resolve("V1__castra.sql").writeText("CREATE TABLE $schema.castra (nomen text);")
        dir.resolve("V2__nomen_index.sql").writeText(
            """
            -- octavius:no-transaction
            SELECT pg_sleep(0.5);
            CREATE INDEX CONCURRENTLY castra_nomen ON $schema.castra (nomen);
            """.trimIndent()
        )

        val results = raceOf(count = 2, dir = dir)

        results.forEachIndexed { index, result ->
            assertTrue(result.isSuccess, "migrator $index failed: ${result.exceptionOrNull()}")
        }
        val valid = MigrationTestDatabase.session().use { session ->
            session.createNativeQuery("SELECT indisvalid FROM pg_index WHERE indexrelid = to_regclass($1)")
                .fetchFieldStrict<Boolean>("$schema.castra_nomen")
        }
        assertTrue(valid, "the index should have been built to the end")
    }
}
