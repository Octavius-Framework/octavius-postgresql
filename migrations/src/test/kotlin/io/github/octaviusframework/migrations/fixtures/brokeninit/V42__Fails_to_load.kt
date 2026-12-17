package io.github.octaviusframework.migrations.fixtures.brokeninit

import io.github.octaviusframework.driver.session.OctaviusSessionOperations
import io.github.octaviusframework.migrations.OctaviusMigration

/** A migration whose static initialiser throws, which the JVM reports inside an `ExceptionInInitializerError`. */
class V42__Fails_to_load : OctaviusMigration {

    override fun migrate(session: OctaviusSessionOperations) = Unit

    private companion object {
        init {
            error("the granary is empty")
        }
    }
}
