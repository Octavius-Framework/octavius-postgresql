package io.github.octaviusframework.migrations.fixtures.objects

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.OctaviusMigration

/** Has a constructor that takes no arguments, and a private one. */
object V61__Is_an_object : OctaviusMigration {
    override fun migrate(session: OctaviusSessionOperations) = Unit
}
