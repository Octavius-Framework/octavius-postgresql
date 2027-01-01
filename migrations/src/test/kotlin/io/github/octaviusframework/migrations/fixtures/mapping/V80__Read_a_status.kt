package io.github.octaviusframework.migrations.fixtures.mapping

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.MigrationTestDatabase
import io.github.octaviusframework.migrations.OctaviusMigration

/** Maps a value of a type it does not create, so it runs only where the catalog knows that type. */
class V80__Read_a_status : OctaviusMigration {
    override fun migrate(session: OctaviusSessionOperations) {
        session.createNativeQuery("SELECT 'IN_GARRISON'::${MigrationTestDatabase.SCHEMA}.legio_status")
            .fetchFieldStrict<String>()
    }
}
