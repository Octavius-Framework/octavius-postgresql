package io.github.octaviusframework.client.dynamic

import io.github.octaviusframework.client.OctaviusClient
import io.github.octaviusframework.driver.exception.InvalidOperationException
import io.github.octaviusframework.driver.exception.MappingException
import io.github.octaviusframework.driver.registry.GlobalCatalogStore
import io.github.octaviusframework.serializer.octaviusJson
import io.github.octaviusframework.serializer.octaviusSnakeCaseJson
import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import io.github.octaviusframework.testsupport.TestDatabase
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * Covers `dynamic_dto` registrations made through more than one client on the same database.
 *
 * The names are the database's, and so is the Json their payloads go through: every client on it reads the
 * names any of them registered, with the Json any of them set last. Every test starts from a dropped
 * registry and drops it again on the way out, since the registry lives in the driver's catalog and would
 * otherwise carry one test's registrations into the next.
 */
class DynamicTypesAcrossClientsTest : AbstractIntegrationTest() {

    @Serializable
    data class Grant(val province: String, val iugera: Int)

    @Serializable
    data class Citation(val text: String)

    @Serializable
    data class Stipend(val provinceName: String, val annualAmount: Int)

    override val schema = DYNAMIC_DTO_DDL

    @BeforeEach
    @AfterEach
    fun dropRegistry() {
        GlobalCatalogStore.removeCatalog(TestDatabase.URL)
    }

    /** Runs [block] with two clients on the same database, each on a pool of its own. */
    private fun withTwoClients(block: (OctaviusClient, OctaviusClient) -> Unit) {
        TestDatabase.dataSource().use { dsA ->
            TestDatabase.dataSource().use { dsB ->
                OctaviusClient.fromDataSource(dsA).use { a ->
                    OctaviusClient.fromDataSource(dsB).use { b -> block(a, b) }
                }
            }
        }
    }

    private val grantSql = "SELECT dynamic_dto('grant', jsonb_build_object('province', 'Asia', 'iugera', 7))"

    // --- One set of names per database ------------------------------------------------------------

    @Test
    fun `a name registered through one client, or through both, reads back through both`() {
        withTwoClients { a, b ->
            a.dynamicTypes.register<Grant>("grant")
            b.dynamicTypes.register<Citation>("citation")
            b.dynamicTypes.register<Grant>("grant")

            assertEquals(Grant("Asia", 7), a.rawQuery(grantSql).fetchFieldStrict<Any>())
            assertEquals(Grant("Asia", 7), b.rawQuery(grantSql).fetchFieldStrict<Any>())
        }
    }

    @Test
    fun `a class registered through one client is written through the other`() {
        withTwoClients { a, b ->
            a.dynamicTypes.register<Grant>("grant")
            b.dynamicTypes.register<Citation>("citation")

            // An array element, whose type the array declares - the write that failed the same way.
            val grants = listOf(Grant("Asia", 7), Grant("Gallia", 120))
            assertEquals(
                grants,
                b.rawQuery("SELECT @xs::public.dynamic_dto[]").fetchFieldStrict<List<Grant>>("xs" to grants)
            )
            assertEquals(Citation("ob civem servatum"), a.rawQuery("SELECT @x").fetchFieldStrict<Any>("x" to Citation("ob civem servatum")))
        }
    }

    // --- What is refused, now that the names are shared -------------------------------------------

    @Test
    fun `a name taken on the database is refused to another client's class, and a class cannot take two names`() {
        withTwoClients { a, b ->
            a.dynamicTypes.register<Grant>("grant")

            // Two classes of one simple name, told apart
            val taken = assertFailsWith<InvalidOperationException> { b.dynamicTypes.register<Elsewhere.Grant>("grant") }
            for (named in listOf(Grant::class.qualifiedName!!, Elsewhere.Grant::class.qualifiedName!!)) {
                assertTrue(taken.details!!.contains(named), taken.details)
            }

            val twice = assertFailsWith<InvalidOperationException> { a.dynamicTypes.register<Grant>("land_grant") }
            assertTrue(twice.details!!.contains("'grant'"), twice.details)
        }
    }

    object Elsewhere {
        @Serializable
        data class Grant(val province: String, val iugera: Int)
    }

    // --- One Json per database --------------------------------------------------------------------

    private val camelCaseStipend =
        "SELECT dynamic_dto('stipend', jsonb_build_object('provinceName', 'Aegyptus', 'annualAmount', 500))"

    @Test
    fun `the Json one client sets reads payloads through the other`() {
        // Under the default snake_case keys this payload does not decode at all.
        withTwoClients { a, b ->
            a.dynamicTypes.useJson(octaviusJson)
            b.dynamicTypes.register<Stipend>("stipend")

            assertEquals(Stipend("Aegyptus", 500), b.rawQuery(camelCaseStipend).fetchFieldStrict<Any>())
        }
    }

    @Test
    fun `the Json set last is the one in use`() {
        withTwoClients { a, b ->
            a.dynamicTypes.register<Stipend>("stipend")
            a.dynamicTypes.useJson(octaviusJson)
            b.dynamicTypes.useJson(octaviusSnakeCaseJson)

            assertFailsWith<MappingException> { a.rawQuery(camelCaseStipend).fetchFieldStrict<Stipend>() }
            assertEquals(
                Stipend("Aegyptus", 500),
                a.rawQuery(
                    "SELECT dynamic_dto('stipend', jsonb_build_object('province_name', 'Aegyptus', 'annual_amount', 500))"
                ).fetchFieldStrict<Stipend>()
            )
        }
    }

    @Test
    fun `a Json set before any class is registered applies to the classes registered after it`() {
        // Setting it is what puts the converters on the database when it comes first, so a converter the first
        // registration installed later cannot shadow it.
        withTwoClients { a, _ ->
            a.dynamicTypes.useJson(Json(octaviusSnakeCaseJson) { ignoreUnknownKeys = true })
            a.dynamicTypes.register<Stipend>("stipend")

            val withExtraKey = "SELECT dynamic_dto('stipend', " +
                "jsonb_build_object('province_name', 'Aegyptus', 'annual_amount', 500, 'legacy', 1))"
            assertEquals(Stipend("Aegyptus", 500), a.rawQuery(withExtraKey).fetchFieldStrict<Stipend>())
        }
    }
}
