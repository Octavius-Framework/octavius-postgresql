package io.github.octaviusframework.migrations.fixtures.declared

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.OctaviusMigration

/** What the two migrations here declare, for a test to change between runs as an edit to the class would. */
object DeclaredChecksums {
    var versioned = 3L
    var repeatable = 7L
}

class V50__Declares_a_checksum : OctaviusMigration {
    override val checksum: Long get() = DeclaredChecksums.versioned
    override fun migrate(session: OctaviusSessionOperations) = Unit
}

class R__Declares_a_checksum : OctaviusMigration {
    override val checksum: Long get() = DeclaredChecksums.repeatable
    override fun migrate(session: OctaviusSessionOperations) = Unit
}
