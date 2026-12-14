package io.github.octaviusframework.migrations.fixtures.unbuildable

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.OctaviusMigration

/** A migration the scan has nothing against, whose constructor throws once its turn comes. */
class V41__Fails_to_build : OctaviusMigration {

    init {
        error("the quarry is closed")
    }

    override fun migrate(session: OctaviusSessionOperations) = Unit
}
