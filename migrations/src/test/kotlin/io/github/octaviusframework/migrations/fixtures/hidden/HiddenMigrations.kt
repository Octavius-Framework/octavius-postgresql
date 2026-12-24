package io.github.octaviusframework.migrations.fixtures.hidden

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.OctaviusMigration

/** Not public in the bytecode either, though its constructor is. */
private class V60__Is_private : OctaviusMigration {
    override fun migrate(session: OctaviusSessionOperations) = Unit
}
