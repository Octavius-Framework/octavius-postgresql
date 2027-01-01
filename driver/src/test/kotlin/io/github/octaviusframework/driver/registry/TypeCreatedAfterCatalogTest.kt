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

    enum class Ordo { Senatorius, Equester }

    private val createOrdo = "CREATE TYPE ordo AS ENUM ('SENATORIUS', 'EQUESTER')"

    @AfterEach
    fun dropTheType() {
        openSession().use { it.createNativeQuery("DROP TYPE IF EXISTS ordo").execute() }
        GlobalCatalogStore.removeCatalog(TestDatabase.URL)
    }

    @Test
    fun `it is not found in a column, in a record or as a declared type, until reloadTypes reads it`() {
        openSession().use { session ->
            session.createNativeQuery(createOrdo).execute()
            val uses = listOf(
                { session.createNativeQuery("SELECT 'EQUESTER'::ordo::text, 'EQUESTER'::ordo").fetchRowStrict() },
                { session.createNativeQuery("SELECT ROW('Marcus', 'EQUESTER'::ordo)").fetchRowStrict() },
                { session.createNativeQuery("SELECT $1::text").fetchRowStrict("EQUESTER".withPgType("ordo")) }
            )
            for (use in uses) {
                val e = assertFailsWith<TypeException> { use() }
                assertEquals(TypeExceptionReason.TYPE_NOT_FOUND, e.reason)
                assertContains(e.details.orEmpty(), "reloadTypes()")
            }

            session.reloadTypes()
            for (use in uses) use()
        }
    }

    @Test
    fun `a reload reaches the session whose catalog was dropped while it was open`() {
        openSession().use { session ->
            GlobalCatalogStore.removeCatalog(TestDatabase.URL)

            session.createNativeQuery(createOrdo).execute()
            session.reloadTypes()
            session.typeManager.registerEnum<Ordo>()

            assertEquals(Ordo.Equester, session.createNativeQuery("SELECT 'EQUESTER'::ordo").fetchField<Ordo>())
        }
    }
}
