package io.github.octaviusframework.driver.initialization

import io.github.octaviusframework.driver.exception.InitializationException
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.util.Properties
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** A notice handler or a token provider named by its class, as a URL can name one. */
class NamedClassTest {

    /** What a class named in a property did on its way in. */
    object Witness {
        var initialized = false
        var constructed = false
    }

    /** A class with a public no-arg constructor that is neither a handler nor a provider. */
    class Bystander {
        init {
            Witness.constructed = true
        }

        companion object {
            init {
                Witness.initialized = true
            }
        }
    }

    @Test
    fun `a named class that is not a handler or a provider is refused before any of its code runs`() {
        for (property in listOf("noticeHandlerClassName", "oauthTokenProviderClassName")) {
            val ex = assertThrows<InitializationException> {
                // Refused before anything is connected to, so nothing needs to listen there.
                OctaviusConnectionFactory.createConnection(
                    "jdbc:octavius://127.0.0.1:1/senatus",
                    Properties().apply { setProperty(property, Bystander::class.java.name) }
                )
            }

            assertFalse(Witness.initialized, "$property ran the static initializer")
            assertFalse(Witness.constructed, "$property ran the constructor")
            assertTrue(ex.details!!.contains("${Bystander::class.java.name} is not a"), ex.details)
        }
    }
}
