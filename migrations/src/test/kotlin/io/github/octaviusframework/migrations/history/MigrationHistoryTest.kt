package io.github.octaviusframework.migrations.history

import io.github.octaviusframework.driver.exception.ConstraintViolationException
import io.github.octaviusframework.driver.session.OctaviusSession
import io.github.octaviusframework.migrations.MigrationTestDatabase
import io.github.octaviusframework.migrations.MigrationVersion
import io.github.octaviusframework.migrations.discovery.DiscoveredMigration
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class MigrationHistoryTest {

    private val history = MigrationHistory(MigrationTestDatabase.SCHEMA, "test_history")

    @BeforeEach
    fun freshSchema() = MigrationTestDatabase.reset()

    companion object {
        private const val CHECKSUM = 123L

        @JvmStatic
        @AfterAll
        fun cleanUp() = MigrationTestDatabase.drop()
    }

    private fun <T> withHistory(block: (OctaviusSession) -> T): T =
        MigrationTestDatabase.session().use { session ->
            history.bootstrap(session)
            block(session)
        }

    private fun sqlMigration(
        version: String?,
        description: String = "a migration",
        script: String = "V${version}__a_migration.sql"
    ) = DiscoveredMigration.Sql(
        version = version?.let { MigrationVersion.parse(it) },
        description = description,
        script = script,
        origin = "test:$script",
        checksum = CHECKSUM,
        transactional = true,
        content = "SELECT 1;"
    )

    @Test
    fun `bootstrap creates a schema that is not there`() {
        MigrationTestDatabase.drop()
        MigrationTestDatabase.session().use { session ->
            MigrationHistory(MigrationTestDatabase.SCHEMA, "test_history").bootstrap(session)
            assertTrue(history.exists(session))
        }
    }

    @Test
    fun `a checksum above Int MAX survives the round trip`() {
        // The column is bigint for this reason: CRC32 is unsigned and half its range does not fit an int.
        val big = 4_294_967_290L
        val applied = withHistory { session ->
            history.record(session, sqlMigration("1"), MigrationState.SUCCESS, 1, checksum = big)
            history.readAll(session).single()
        }
        assertEquals(big, applied.checksum)
    }

    @Test
    fun `rows come back oldest first`() {
        val versions = withHistory { session ->
            // Recorded out of order on purpose: the order that comes back is the order they were applied in,
            // which is not the same question as what their versions are.
            history.record(session, sqlMigration("3", script = "V3__c.sql"), MigrationState.SUCCESS, 1, CHECKSUM)
            history.record(session, sqlMigration("1", script = "V1__a.sql"), MigrationState.SUCCESS, 1, CHECKSUM)
            history.record(session, sqlMigration("2", script = "V2__b.sql"), MigrationState.SUCCESS, 1, CHECKSUM)
            history.readAll(session).map { it.version?.canonical }
        }
        assertEquals(listOf("3", "1", "2"), versions)
    }

    @Test
    fun `two rows cannot claim one version`() {
        // The last line of defence. Discovery refuses this first, but two migrators racing past each other
        // would get here, and the index is what makes that a failure rather than a mess.
        assertThrows<ConstraintViolationException> {
            withHistory { session ->
                history.record(session, sqlMigration("1", script = "V1__a.sql"), MigrationState.SUCCESS, 1, CHECKSUM)
                history.record(session, sqlMigration("1", script = "V1__b.sql"), MigrationState.SUCCESS, 1, CHECKSUM)
            }
        }
    }
}
