package io.github.octaviusframework.driver.initialization

import io.github.octaviusframework.driver.jdbc.getOctaviusSession
import io.github.octaviusframework.driver.properties.OctaviusProperties
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * What the property is for: the name the *server* reports back for this connection. Everything else
 * about it - parsing, rendering, precedence - is settled without a server; this is the one part that
 * only PostgreSQL can answer.
 */
class ApplicationNameTest : AbstractIntegrationTest() {

    private fun properties(query: String = "") = OctaviusProperties.parse(TestDatabase.URL + query).apply {
        user = TestDatabase.USER
        password = TestDatabase.PASSWORD
    }

    /** What `pg_stat_activity` shows for this connection's own backend. */
    private fun reportedName(properties: OctaviusProperties): String =
        getOctaviusSession(properties).use { session ->
            session.createNativeQuery("SELECT application_name FROM pg_stat_activity WHERE pid = pg_backend_pid()")
                .fetchRowStrict()
                .get<String>(0)
        }

    @Test
    fun `should reach the server from wherever it is set, the property ahead of additionalProperties`() {
        assertEquals("CuriaApi", reportedName(properties("?application_name=CuriaApi")))
        assertEquals("by-hand", reportedName(properties().apply { additionalProperties["application_name"] = "by-hand" }))
        assertEquals("typed", reportedName(properties().apply {
            additionalProperties["application_name"] = "by-hand"
            applicationName = "typed"
        }))
    }

    @Test
    fun `should name the driver when nothing is set`() {
        assertEquals("Octavius Driver", reportedName(properties()))
    }
}
