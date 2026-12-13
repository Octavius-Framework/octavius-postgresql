package io.github.octaviusframework.driver.exception

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.oshai.kotlinlogging.KotlinLogging
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull

class DatabaseSystemExceptionTest : AbstractIntegrationTest() {

    companion object {
        private val logger = KotlinLogging.logger {}
    }

    override val schema = "CREATE EXTENSION dblink"

    @Test
    fun `a server the database could not reach is not this session's connection, which goes on`() {
        openSession().use { session ->
            val exception = assertFailsWith<DatabaseSystemException> {
                // Nothing listens on port 1
                session.createNativeQuery("SELECT id FROM dblink('host=127.0.0.1 port=1', 'SELECT 1') AS provincia(id int)")
                    .fetchRows()
            }
            logger.error(exception) { "" }
            assertEquals("08001", exception.sqlState)
            // The message says only that a connection failed; which one is in the detail
            assertContains(exception.getDetailedMessage(), assertNotNull(exception.serverErrorMessage?.detail))

            assertEquals(1, session.createNativeQuery("SELECT 1").fetchFieldStrict<Int>())
        }
    }
}
