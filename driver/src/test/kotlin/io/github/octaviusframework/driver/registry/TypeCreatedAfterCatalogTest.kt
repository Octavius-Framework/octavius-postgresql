package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.driver.exception.TypeException
import io.github.octaviusframework.driver.exception.TypeExceptionReason
import io.github.octaviusframework.driver.type.withPgType
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/**
 * A type created after the catalog was read is not found wherever it turns up, a column, a field of a record or a
 * parameter declared as it, and the details say that `reloadTypes()` reads it.
 */
class TypeCreatedAfterCatalogTest : AbstractIntegrationTest() {

    private val createOrdo = "CREATE TYPE ordo AS ENUM ('SENATORIUS', 'EQUESTER')"

    @AfterEach
    fun dropTheType() {
        openSession().use { it.createNativeQuery("DROP TYPE IF EXISTS ordo").execute() }
        GlobalCatalogStore.removeCatalog(TestDatabase.URL)
    }

    private fun assertNotFoundNamingReload(block: () -> Unit) {
        val e = assertFailsWith<TypeException> { block() }
        assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, e.reason)
        assertContains(e.details.orEmpty(), "reloadTypes()")
    }

    @Test
    fun `a column of it is not found until reloadTypes reads it`() {
        openSession().use { session ->
            session.createNativeQuery(createOrdo).execute()

            assertNotFoundNamingReload { session.createNativeQuery("SELECT 'EQUESTER'::ordo").fetchRowStrict() }

            session.reloadTypes()
            assertEquals("EQUESTER", session.createNativeQuery("SELECT 'EQUESTER'::ordo").fetchField<String>())
        }
    }

    @Test
    fun `a field of a record of it is not found, as a column of it is, rather than missing a codec`() {
        openSession().use { session ->
            session.createNativeQuery(createOrdo).execute()

            assertNotFoundNamingReload {
                session.createNativeQuery("SELECT ROW('Marcus', 'EQUESTER'::ordo)").fetchRowStrict()
            }
        }
    }

    @Test
    fun `a parameter declared as it is not found`() {
        openSession().use { session ->
            session.createNativeQuery(createOrdo).execute()

            assertNotFoundNamingReload {
                session.createNativeQuery("SELECT $1::text").fetchField<String>("EQUESTER".withPgType("ordo"))
            }
        }
    }
}
