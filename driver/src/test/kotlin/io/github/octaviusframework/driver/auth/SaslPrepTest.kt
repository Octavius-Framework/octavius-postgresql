package io.github.octaviusframework.driver.auth

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * Logins with passwords the server put through SASLprep, or tried to, when the role's password was set.
 *
 * A candidate for office stood out in a whitened toga, the toga candida; here `candidatus` stands out by a password
 * that is not plain ASCII, and each test sets it with `CREATE ROLE`, so the server derives the stored key itself.
 */
class SaslPrepTest : AbstractIntegrationTest() {

    private fun assertLogsInWith(password: String) {
        openSession().use { session ->
            session.createNativeQuery("DROP ROLE IF EXISTS candidatus").execute()
            session.createNativeQuery("CREATE ROLE candidatus LOGIN PASSWORD '$password'").execute()
        }
        openSession { user = "candidatus"; this.password = password }.use { session ->
            assertEquals("candidatus", session.createNativeQuery("SELECT current_user").fetchFieldStrict<String>())
        }
    }

    @AfterEach
    fun dropRole() {
        openSession().use { it.createNativeQuery("DROP ROLE IF EXISTS candidatus").execute() }
    }

    @Test
    fun `logs in with a password SASLprep rewrites`() {
        // A non-ASCII space it maps to an ASCII one
        assertLogsInWith("Roma aeterna")
        // A soft hyphen it maps to nothing
        assertLogsInWith("Senatus­Populusque")
        // A ligature, full-width letters and an accent given as a combining mark, for NFKC
        assertLogsInWith("ﬁdes ＳＰＱＲ Clélia")
    }

    @Test
    fun `logs in with a password SASLprep refuses, hashed as it is`() {
        // A prohibited character
        assertLogsInWith("Roma aeterna‎")
        // A character unassigned in the Unicode it goes by
        assertLogsInWith("Roma aeternaȡ")
        // Right-to-left mixed with left-to-right
        assertLogsInWith("שלום Roma")
        // Nothing left once mapped
        assertLogsInWith("­­")
    }
}
