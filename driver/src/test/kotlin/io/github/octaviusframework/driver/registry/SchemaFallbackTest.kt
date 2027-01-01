package io.github.octaviusframework.driver.registry

import io.github.octaviusframework.testsupport.AbstractIntegrationTest
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals

/**
 * One type name registered once without a schema and once with one: the schema named gets its own class, and every
 * other schema falls back to the one registered without, whichever was registered first.
 */
class SchemaFallbackTest : AbstractIntegrationTest() {

    data class Address(val city: String, val street: String)
    data class ProvincialAddress(val city: String, val street: String)

    enum class Rank { Legatus, Tribunus }
    enum class ProvincialRank { Legatus, Tribunus }

    override val schema = """
        CREATE SCHEMA provincia;
        CREATE SCHEMA italia;
        CREATE TYPE address AS (city text, street text);
        CREATE TYPE provincia.address AS (city text, street text);
        CREATE TYPE italia.address AS (city text, street text);
        CREATE TYPE rank AS ENUM ('LEGATUS', 'TRIBUNUS');
        CREATE TYPE provincia.rank AS ENUM ('LEGATUS', 'TRIBUNUS');
        CREATE TYPE italia.rank AS ENUM ('LEGATUS', 'TRIBUNUS');
    """.trimIndent()

    @BeforeAll
    fun register() {
        openSession().use { session ->
            session.typeManager.registerAutoComposite<Address>("address")
            session.typeManager.registerAutoComposite<ProvincialAddress>("address", "provincia")
            session.typeManager.registerEnum<ProvincialRank>("rank", "provincia")
            session.typeManager.registerEnum<Rank>("rank")
        }
    }

    @Test
    fun `read as Any, the schema named takes its own class and every other the shared one`() {
        openSession().use { session ->
            val row = session.createNativeQuery(
                """
                SELECT ROW('Londinium', 'Watling Street')::provincia.address,
                       ROW('Roma', 'Via Sacra')::address,
                       ROW('Capua', 'Via Appia')::italia.address,
                       'LEGATUS'::provincia.rank,
                       'LEGATUS'::rank,
                       'TRIBUNUS'::italia.rank
                """.trimIndent()
            ).fetchRowStrict()

            assertEquals(
                listOf(
                    ProvincialAddress("Londinium", "Watling Street"),
                    Address("Roma", "Via Sacra"),
                    Address("Capua", "Via Appia"),
                    ProvincialRank.Legatus,
                    Rank.Legatus,
                    Rank.Tribunus
                ),
                List(6) { row.get<Any>(it) }
            )
        }
    }

    @Test
    fun `each class goes out as the type it was registered under`() {
        openSession().use { session ->
            val sent = listOf(
                ProvincialAddress("Londinium", "Watling Street"), Address("Roma", "Via Sacra"),
                ProvincialRank.Legatus, Rank.Legatus
            ).map { session.createNativeQuery("SELECT pg_typeof($1)::text").fetchFieldStrict<String>(it) }

            assertEquals(listOf("provincia.address", "address", "provincia.rank", "rank"), sent)
        }
    }
}
